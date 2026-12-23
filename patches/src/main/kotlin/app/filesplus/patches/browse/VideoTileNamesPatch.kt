package app.filesplus.patches.browse

import app.filesplus.patches.shared.Constants
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableField
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

private const val HOOK = "${Constants.EXT}browse/VideoTileNames;"
private const val VIEW = "Landroid/view/View;"
private const val OBJECT = "Ljava/lang/Object;"
private const val STRING = "Ljava/lang/String;"
private const val THROWABLE = "Ljava/lang/Throwable;"
private const val MARKER = "modKitStorageGrid"

/** The app's tile code: image check, video check, then the "show title" builder call. */
private val TITLE_DECISION = listOf(
    Opcode.INVOKE_STATIC, Opcode.MOVE_RESULT, Opcode.CONST_4, Opcode.IF_NEZ,
    Opcode.INVOKE_STATIC, Opcode.MOVE_RESULT, Opcode.IF_NEZ, Opcode.MOVE, Opcode.GOTO, Opcode.MOVE,
    Opcode.INVOKE_VIRTUAL,
)

val videoTileNamesPatch = bytecodePatch(
    name = "Video names in storage grid",
    description = "Shows the file name on video tiles in the storage browser's grid, like audio and documents.",
    default = true,
) {
    compatibleWith(Constants.COMPATIBILITY_FILES)
    dependsOn(browserResources)

    execute {
        val binder = tileFingerprint("file tile binder") {
            it.parameterTypes.size == 2 && it.parameterTypes[0] == VIEW && it.parameterTypes[1] != OBJECT &&
                it.returnType == "V" && it.string("OnGridViewItemClicked") && it.string("OnGridViewItemLongClicked") &&
                classDefBy(it.definingClass).methods.any { m -> m.resource("layout/square_item_view") }
        }
        val owner = mutableClassDefBy(binder.definingClass)

        // The storage browser builds its file binder with the only 4-argument constructor; other screens use the 6-argument one.
        val storageInit = owner.methods.single {
            it.name == "<init>" && it.parameterTypes.size == 4 && it.parameterTypes[3] == "Z"
        }
        check(owner.methods.count { it.name == "<init>" } == 2) { "Video tile names: binder constructors changed" }
        val callers = mutableListOf<Method>()
        classDefForEach { c ->
            c.methods.filterTo(callers) { m -> m.calls().any { call -> call.toString() == storageInit.toString() } }
        }
        check(callers.size == 1 && callers.single().resource("layout/advanced_browsing_browser_fragment_v2")) {
            "Video tile names: the 4-argument binder is not only the storage browser's (${callers.size} callers)"
        }
        println("Video tile names fingerprint storage binder caller: 1 match (${callers.single()})")

        val marker = MutableField(ImmutableField(owner.type, MARKER, "Z",
            AccessFlags.PUBLIC.value, null, emptySet(), emptySet()))
        owner.fields.add(marker)
        val init = owner.methods.single { it.toString() == storageInit.toString() }
        val initCode = init.code()
        val ret = initCode.indices.single { initCode[it].opcode == Opcode.RETURN_VOID }
        val params = 1 + init.parameterTypes.size
        check(init.implementation!!.registerCount > params) { "Video tile names: no local register in the constructor" }
        init.addInstructions(ret, """
            const/4 v0, 0x1
            iput-boolean v0, p0, $marker
        """.trimIndent())

        // Find the title decision in the binder.
        val bind = owner.methods.single { it.toString() == binder.toString() }
        val code = bind.code()
        val starts = code.indices.filter { i ->
            i + TITLE_DECISION.size <= code.size &&
                code.subList(i, i + TITLE_DECISION.size).map { it.opcode } == TITLE_DECISION
        }.filter { i ->
            val image = code[i].ref() as? MethodReference
            val video = code[i + 4].ref() as? MethodReference
            val set = code[i + 10].ref() as? MethodReference
            image != null && video != null && set != null &&
                image.parameterTypes.map { it.toString() } == listOf(STRING) && image.returnType == "Z" &&
                video.parameterTypes.map { it.toString() } == listOf(STRING) && video.returnType == "Z" &&
                image.definingClass == video.definingClass && image.name != video.name &&
                set.parameterTypes.map { it.toString() } == listOf("Z") && set.returnType == "V"
        }
        check(starts.size == 1) { "Video tile names: expected 1 title decision, got ${starts.size}" }
        val start = starts.single()
        val imageCall = code[start] as FiveRegisterInstruction
        val videoCall = code[start + 4] as FiveRegisterInstruction
        val setCall = code[start + 10] as FiveRegisterInstruction
        val mime = videoCall.registerC
        val flag = setCall.registerD
        check(imageCall.registerCount == 1 && videoCall.registerCount == 1 && imageCall.registerC == mime &&
            setCall.registerCount == 2) { "Video tile names: title decision registers changed" }
        check((code[start + 7] as TwoRegisterInstruction).registerA == flag &&
            (code[start + 9] as TwoRegisterInstruction).registerA == flag) { "Video tile names: title flag register changed" }
        val videoCheck = code[start + 4].ref() as MethodReference

        // `this` is copied once at the top and kept until the hook; nothing jumps back over it afterwards.
        val first = code.first()
        check(first.opcode == Opcode.MOVE_OBJECT_FROM16 &&
            (first as TwoRegisterInstruction).registerB == bind.implementation!!.registerCount - 3) {
            "Video tile names: binder no longer copies this first"
        }
        val self = (first as TwoRegisterInstruction).registerA
        check(code[start + 8].opcode == Opcode.GOTO && (code[start + 8] as OffsetInstruction).codeOffset ==
            code[start + 8].codeUnits + code[start + 9].codeUnits) { "Video tile names: the shown-title path changed" }
        val hook = start + 10
        check(code.subList(1, hook).none { (it as? OneRegisterInstruction)?.registerA == self ||
            (it as? TwoRegisterInstruction)?.let { op -> op.registerA == self && !op.opcode.name.startsWith("IPUT") &&
                !op.opcode.name.startsWith("IF_") } == true }) { "Video tile names: this register is reused before the hook" }
        check(listOf(self, mime, flag).all { it in 0 until 16 }) { "Video tile names: unsafe registers" }
        val offsets = code.runningFold(0) { at, op -> at + op.codeUnits }
        check(code.indices.none { i -> i > hook && code[i] is OffsetInstruction &&
            offsets[i] + (code[i] as OffsetInstruction).codeOffset <= offsets[hook] }) {
            "Video tile names: a branch jumps back over the hook"
        }

        val bridge = MutableMethod(ImmutableMethod(owner.type, "modKitVideoTileTitle",
            listOf(owner.type, "Z", STRING).map { ImmutableMethodParameter(it, emptySet(), null) }, "Z",
            AccessFlags.PRIVATE.value or AccessFlags.STATIC.value, emptySet(), emptySet(), MutableMethodImplementation(5)))
        bridge.addInstructionsWithLabels(0, """
            iget-boolean v0, p0, $marker
            invoke-static {p2}, $videoCheck
            move-result v1
            invoke-static {p1, v0, v1}, $HOOK->showTitle(ZZZ)Z
            move-result v0
            return v0
            move-exception v0
            invoke-static {v0}, $HOOK->hookError($THROWABLE)V
            return p1
        """.trimIndent())
        val handler = bridge.code().indexOfFirst { it.opcode == Opcode.MOVE_EXCEPTION }
        bridge.implementation!!.apply {
            addCatch(THROWABLE, newLabelForIndex(0), newLabelForIndex(handler), newLabelForIndex(handler))
        }
        owner.methods.add(bridge)

        bind.addInstructions(hook, """
            invoke-static {v$self, v$flag, v$mime}, $bridge
            move-result v$flag
        """.trimIndent())

        mutableClassDefBy(HOOK).methods.single {
            it.name == "installed" && it.parameterTypes.isEmpty() && it.returnType == "Z"
        }.addInstructions(0, "const/4 v0, 0x1\nreturn v0")
    }
}

private fun Method.code() = implementation?.instructions?.toList().orEmpty()
private fun Instruction.ref() = (this as? ReferenceInstruction)?.reference
private fun Method.calls() = code().mapNotNull { it.ref() as? MethodReference }
private fun Method.string(value: String) = code().any { (it.ref() as? StringReference)?.string == value }
private fun Method.resource(name: String) = code().any { (it as? WideLiteralInstruction)?.wideLiteral == browserResourceId(name) }

private fun BytecodePatchContext.tileFingerprint(label: String, predicate: (Method) -> Boolean): Method {
    val hits = mutableListOf<Method>()
    classDefForEach { it.methods.filterTo(hits, predicate) }
    check(hits.size == 1) { "Video tile names fingerprint $label: expected 1 match, got ${hits.size}" }
    return hits.single().also { println("Video tile names fingerprint $label: 1 match ($it)") }
}
