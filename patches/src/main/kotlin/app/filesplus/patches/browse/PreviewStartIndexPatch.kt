package app.filesplus.patches.browse

import app.filesplus.patches.shared.Constants
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.*
import com.android.tools.smali.dexlib2.iface.reference.*
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

private const val HOOK = "${Constants.EXT}browse/PreviewStartIndex;"
private const val OBJECT = "Ljava/lang/Object;"
private const val LIST = "Ljava/util/List;"
private const val STRING = "Ljava/lang/String;"
private const val INDEX_OF = "->indexOf(${OBJECT})I"
private const val ENTRY_POINT = "ADVANCED_BROWSER"
private const val MAX = "Ljava/lang/Math;->max(II)I"
private const val THROWABLE = "Ljava/lang/Throwable;"

private fun Method.code() = implementation?.instructions?.toList().orEmpty()
private fun Instruction.ref() = (this as? ReferenceInstruction)?.reference
private fun Method.hasString(value: String) = code().any { (it.ref() as? StringReference)?.string == value }

private fun BytecodePatchContext.uniqueMethod(label: String, predicate: (Method) -> Boolean): Method {
    val matches = mutableListOf<Method>()
    classDefForEach { it.methods.filterTo(matches, predicate) }
    check(matches.size == 1) { "Preview index $label: expected 1 match, got ${matches.size}" }
    return matches.single().also { println("Preview index fingerprint $label: 1 match ($it)") }
}

private fun Instruction.arguments(): List<Int> = when (this) {
    is FiveRegisterInstruction -> listOf(registerC, registerD, registerE, registerF, registerG).take(registerCount)
    is RegisterRangeInstruction -> (startRegister until startRegister + registerCount).toList()
    else -> error("Preview index expected an invoke instruction, found $opcode")
}

private fun BytecodePatchContext.advancedBrowserEntryPoint(tapCandidates: List<Method>): FieldReference {
    val enumTypes = tapCandidates.flatMap { method ->
        method.code().filter { it.opcode == Opcode.SGET_OBJECT }.mapNotNull { instruction ->
            (instruction.ref() as? FieldReference)?.takeIf { it.type == it.definingClass }?.type
        }
    }.toSet()
    val initializer = uniqueMethod("entry-point enum initializer") {
        it.name == "<clinit>" && it.definingClass in enumTypes &&
            it.hasString(ENTRY_POINT) && it.hasString("ENTRY_POINT_UNKNOWN") && it.hasString("PREVIEW_GATEWAY")
    }
    val code = initializer.code()
    val name = code.indexOfFirst { (it.ref() as? StringReference)?.string == ENTRY_POINT }
    val nameRegister = (code[name] as OneRegisterInstruction).registerA
    val init = code.drop(name + 1).first {
        val call = it.ref() as? MethodReference
        call?.name == "<init>" && call.definingClass == initializer.definingClass
    }
    check(init.arguments()[1] == nameRegister) { "Preview index entry-point enum name argument changed" }
    val receiver = init.arguments().first()
    return code.drop(code.indexOf(init) + 1).firstNotNullOf { instruction ->
        val field = instruction.ref() as? FieldReference
        field?.takeIf {
            instruction.opcode == Opcode.SPUT_OBJECT && (instruction as OneRegisterInstruction).registerA == receiver &&
                it.definingClass == initializer.definingClass && it.type == initializer.definingClass
        }
    }
}

private fun BytecodePatchContext.windowConstructor(): Method {
    val constructor = uniqueMethod("window constructor") {
        val types = it.parameterTypes
        it.name == "<init>" && types.size == 7 && types[0].toString().startsWith("L") &&
            types[0] == types[1] && types.drop(2).all { type -> type == "I" } &&
            it.hasString("Null fileContainers") && it.hasString("Null fileInfos")
    }
    val builder = uniqueMethod("file window builder") {
        it.parameterTypes == listOf(OBJECT) && it.returnType == OBJECT &&
            it.code().any { instruction -> instruction.ref() == constructor } &&
            it.code().any { instruction -> instruction.ref().toString() == MAX }
    }
    val code = builder.code()
    val build = code.single { it.ref() == constructor }
    val max = code.indices.single { code[it].ref().toString() == MAX }
    val maxArgs = code[max].arguments()
    val zero = code[max - 1]
    val difference = code[max - 2]
    check(zero.opcode == Opcode.CONST_4 && (zero as OneRegisterInstruction).registerA == maxArgs[0] &&
        (zero as WideLiteralInstruction).wideLiteral == 0L && difference.opcode == Opcode.SUB_INT &&
        (difference as ThreeRegisterInstruction).registerA == maxArgs[1] &&
        difference.registerB == build.arguments()[3] && difference.registerC == build.arguments()[4]) {
        "Preview index window builder no longer passes the file slice's offset and folder total"
    }
    // The builder slices files from max(0, offset - folderTotal) and passes those two counts
    // after the folder and file lists. The constructor maps the arguments to the window fields.
    return constructor
}

private fun Method.windowField(argument: Int, opcode: Opcode): FieldReference {
    val receiver = implementation!!.registerCount - parameterTypes.size - 1
    return code().filterIsInstance<TwoRegisterInstruction>().single {
        it.opcode == opcode && it.registerB == receiver && it.registerA == receiver + argument + 1
    }.ref() as FieldReference
}

private fun List<Instruction>.branchTarget(index: Int): Int {
    val address = take(index).sumOf { it.codeUnits } + (this[index] as OffsetInstruction).codeOffset
    var current = 0
    return indices.first { i ->
        val isTarget = current == address
        current += this[i].codeUnits
        isTarget
    }
}

private fun Instruction.registers(): List<Int> = when (this) {
    is FiveRegisterInstruction, is RegisterRangeInstruction -> arguments()
    is ThreeRegisterInstruction -> listOf(registerA, registerB, registerC)
    is TwoRegisterInstruction -> listOf(registerA, registerB)
    is OneRegisterInstruction -> listOf(registerA)
    else -> emptyList()
}

private fun BytecodePatchContext.installPreviewBridge(
    owner: String, windowType: String, files: FieldReference, offset: FieldReference, folderTotal: FieldReference,
): MutableMethod {
    val bridge = MutableMethod(ImmutableMethod(owner, "modKitFixPreviewStart",
        listOf("I", windowType, OBJECT).map { ImmutableMethodParameter(it, emptySet(), null) },
        "I", AccessFlags.PRIVATE.value or AccessFlags.STATIC.value, emptySet(), emptySet(),
        MutableMethodImplementation(8)))
    bridge.addInstructions(0, """
        iget-object v1, p1, $files
        iget v3, p1, $offset
        iget v4, p1, $folderTotal
        move v0, p0
        move-object v2, p2
        invoke-static {v0, v1, v2, v3, v4}, $HOOK->fix(I$LIST${OBJECT}II)I
        move-result v0
        return v0
        move-exception v0
        invoke-static {v0}, $HOOK->hookError($THROWABLE)V
        return p0
    """.trimIndent())
    bridge.implementation!!.apply {
        addCatch(THROWABLE, newLabelForIndex(0), newLabelForIndex(8), newLabelForIndex(8))
    }
    mutableClassDefBy(owner).methods.add(bridge)
    return bridge
}

/** The native calculation reuses both the tapped-file register and the loaded window register. */
internal fun BytecodePatchContext.installPreviewStartIndex(storageType: String, fileType: String) {
    val tapCandidates = mutableListOf<Method>()
    classDefForEach { cls ->
        cls.methods.filterTo(tapCandidates) { method ->
            if (method.parameterTypes.size != 1) return@filterTo false
            val body = method.code()
            body.any { it.opcode == Opcode.INSTANCE_OF && (it.ref() as TypeReference).type == fileType } &&
                body.any { it.ref().toString() == "$LIST$INDEX_OF" } &&
                body.any { it.opcode == Opcode.IGET_OBJECT && (it.ref() as FieldReference).definingClass == storageType }
        }
    }
    val entryPoint = advancedBrowserEntryPoint(tapCandidates)
    val constructor = windowConstructor()
    val files = constructor.windowField(1, Opcode.IPUT_OBJECT)
    val offset = constructor.windowField(2, Opcode.IPUT)
    val folderTotal = constructor.windowField(3, Opcode.IPUT)
    val nativeTap = uniqueMethod("storage file tap") { method ->
        method in tapCandidates && method.code().any { it.opcode == Opcode.SGET_OBJECT && it.ref() == entryPoint }
    }
    val tap = mutableClassDefBy(nativeTap.definingClass).methods.single { it.toString() == nativeTap.toString() }
    val code = tap.code()
    val lookup = code.indices.single { code[it].ref().toString() == "$LIST$INDEX_OF" }
    val file = code[lookup].arguments()[1]
    check(code.take(lookup).any {
        it.opcode == Opcode.INSTANCE_OF && (it.ref() as TypeReference).type == fileType &&
            (it as TwoRegisterInstruction).registerB == file
    })
    check(code[lookup + 1].opcode == Opcode.MOVE_RESULT)
    val index = (code[lookup + 1] as OneRegisterInstruction).registerA
    val loadWindow = lookup + 2
    val windowLoad = code[loadWindow]
    val windowField = windowLoad.ref() as FieldReference
    check(windowLoad.opcode == Opcode.IGET_OBJECT && windowField.type == constructor.definingClass &&
        windowField.definingClass == storageType)
    val window = (windowLoad as TwoRegisterInstruction).registerA

    // Both native spacer tests branch to the instruction after the optional decrement.
    val folderCheck = code.indices.single { i ->
        i > loadWindow && code[i].opcode == Opcode.IF_GE &&
            code[i - 1].opcode == Opcode.SUB_INT_2ADDR && (code[i - 1] as TwoRegisterInstruction).registerA == index
    }
    val spacerTest = code.indices.single { i ->
        i > folderCheck && code[i].opcode == Opcode.INSTANCE_OF && (code[i].ref() as TypeReference).type == STRING
    }
    val decrement = code[spacerTest + 2]
    check(code[spacerTest + 1].opcode == Opcode.IF_EQZ && decrement.opcode == Opcode.ADD_INT_LIT8 &&
        (decrement as TwoRegisterInstruction).registerA == index && decrement.registerB == index &&
        (decrement as WideLiteralInstruction).wideLiteral == -1L)
    val join = spacerTest + 3
    check(code.branchTarget(folderCheck) == join && code.branchTarget(spacerTest + 1) == join &&
        code[join].opcode == Opcode.IGET_BOOLEAN)
    check(code.drop(join).first { index in it.registers() }.let {
        it.opcode == Opcode.IPUT && (it as TwoRegisterInstruction).registerA == index
    }) { "Preview index native launch index store changed" }

    val implementation = tap.implementation!!
    check(implementation.tryBlocks.isEmpty())
    val incoming = tap.parameterTypes.size + 1 // Instance callback with a single object parameter.
    val usedBeforeJoin = code.take(join + 1).flatMap { it.registers() }.toSet()
    val scratch = (0 until minOf(16, implementation.registerCount - incoming)).filter { register ->
        register !in usedBeforeJoin && code.drop(join + 1).firstOrNull { register in it.registers() }?.let {
            when (it.opcode) {
                Opcode.IGET_OBJECT -> (it as TwoRegisterInstruction).let { load ->
                    load.registerA == register && load.registerB != register
                }
                Opcode.SGET_OBJECT -> (it as OneRegisterInstruction).registerA == register
                else -> false
            }
        } == true
    }
    check(scratch.size >= 2 && index < 16 && file < 16 && window < 16) {
        "Preview index cannot save the tap operands without clobbering the native callback"
    }
    val (savedFile, savedWindow) = scratch
    val bridge = installPreviewBridge(tap.definingClass, constructor.definingClass, files, offset, folderTotal)
    // Keep the native branch labels on the call so all three spacer paths run the correction.
    val originalJoin = implementation.instructions[join]
    implementation.replaceInstruction(join, BuilderInstruction35c(
        Opcode.INVOKE_STATIC, 3, index, savedWindow, savedFile, 0, 0, bridge,
    ))
    implementation.addInstruction(join + 1, BuilderInstruction11x(
        Opcode.MOVE_RESULT, index,
    ))
    implementation.addInstruction(join + 2, originalJoin)
    tap.addInstructions(loadWindow + 1, "move-object v$savedWindow, v$window")
    tap.addInstructions(lookup, "move-object v$savedFile, v$file")
}
