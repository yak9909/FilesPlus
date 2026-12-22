package app.filesplus.patches.media

import app.filesplus.patches.browse.browserResourceId
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

internal const val VIDEO_VIEW = "Lcom/google/android/apps/nbu/files/mediaconsumption/videoplayer/VideoPlayerView;"
private const val VIEW = "Landroid/view/View;"
private const val OBJECT = "Ljava/lang/Object;"
private const val STRING = "Ljava/lang/String;"
private const val THROWABLE = "Ljava/lang/Throwable;"
internal const val URI_PARSE = "Landroid/net/Uri;->parse(Ljava/lang/String;)Landroid/net/Uri;"

/** The app's ExoPlayer adapter logs one of these in each player method; they name the interface methods. */
private val ROLES = linkedMapOf(
    "getPlaybackSpeed() should be called when player is initialized." to "speed",
    "getPosition() should be called when player is initialized." to "position",
    "bufferForPlaybackMs" to "prepare",
    "pause() should be called when player is initialized." to "pause",
    "pause(position) should be called when player is initialized." to "pauseAt",
    "play(position) should be called when player is initialized." to "playAt",
    "resume() should be called when player is initialized." to "play",
    "seekTo(position) should be called when player is initialized." to "seek",
    "setPlaybackSpeed(playbackSpeed) should be called when player is initialized." to "setSpeed",
    "setVolume(volume) should be called when player is initialized." to "setVolume",
)

/** The app's video page: where it builds and keeps its player, and how it reaches the file. */
internal class VideoPage(
    val page: Method,
    /** The adapter around ExoPlayer, one of the page's two players. */
    val exo: ClassDef,
    val player: ClassDef,
    val callbackType: String,
    /** Index of the instruction that stores the player in [playerField]. */
    val store: Int,
    val playerField: FieldReference,
    val holderReg: Int,
    val viewReg: Int,
    val callbackReg: Int,
    val uriField: FieldReference,
    val requestField: FieldReference,
    val holderRequest: FieldReference,
)

internal fun BytecodePatchContext.findVideoPage(owner: String): VideoPage {
    val page = mediaFingerprint(owner, "video page view") {
        it.returnType == VIEW && it.parameterTypes.size == 3 && it.string("onPlayerViewClicked") &&
            it.resource("layout/video_preview_item_fragment")
    }
    val pageCode = page.code()
    val inits = pageCode.indices.filter { i ->
        val ref = pageCode[i].ref() as? MethodReference
        ref != null && ref.name == "<init>" && pageCode[i].opcode.let { it == Opcode.INVOKE_DIRECT || it == Opcode.INVOKE_DIRECT_RANGE } &&
            ref.parameterTypes.map { p -> p.toString() }.contains(VIDEO_VIEW)
    }
    check(inits.size == 2) { "$owner: expected 2 native players, got ${inits.size}" }
    val exoIndex = inits.single { classDefBy((pageCode[it].ref() as MethodReference).definingClass).methods
        .any { m -> m.string("getPosition() should be called when player is initialized.") } }
    val exoInit = pageCode[exoIndex].ref() as MethodReference
    val exo = classDefBy(exoInit.definingClass)
    val playerType = exo.interfaces.single()
    val player = classDefBy(playerType)
    check(AccessFlags.INTERFACE.isSet(player.accessFlags) && player.methods.count() == 11) {
        "$owner: player interface changed"
    }
    val callbackType = exoInit.parameterTypes.last().toString()
    check(inits.all { (pageCode[it].ref() as MethodReference).parameterTypes.last().toString() == callbackType })

    // Registers of the view and the callback in both constructor calls must agree.
    fun argsOf(i: Int): List<Int> = pageCode[i].arguments().drop(1)
    fun regOf(i: Int, type: String): Int {
        val types = (pageCode[i].ref() as MethodReference).parameterTypes.map { it.toString() }
        return argsOf(i)[types.indexOf(type)]
    }
    val viewReg = regOf(inits[0], VIDEO_VIEW)
    val callbackReg = regOf(inits[0], callbackType)
    check(regOf(inits[1], VIDEO_VIEW) == viewReg && regOf(inits[1], callbackType) == callbackReg) {
        "$owner: player constructor registers differ"
    }
    val store = pageCode.indices.single {
        pageCode[it].opcode == Opcode.IPUT_OBJECT && pageCode[it].field()?.type == playerType
    }
    val playerField = pageCode[store].field()!!
    val holderReg = (pageCode[store] as TwoRegisterInstruction).registerB
    check(store > inits.max()) { "$owner: player stored before it is built" }

    // The page's file: holder -> request -> file proto; the URI string is what the natives parse.
    val parse = pageCode.indices.filter { pageCode[it].ref().toString() == URI_PARSE }
    check(parse.size == 2) { "$owner: expected 2 URI parses" }
    val uriField = pageCode[parse[0] - 1].field()!!
    check(pageCode[parse[1] - 1].field() == uriField && uriField.type == STRING) { "$owner: URI field changed" }
    val fileType = uriField.definingClass
    val requestField = pageCode.mapNotNull { it.field() }.distinct().single { it.type == fileType && it.definingClass != fileType }
    val holderRequest = pageCode.mapNotNull { it.field() }.distinct()
        .single { it.definingClass == playerField.definingClass && it.type == requestField.definingClass }
    return VideoPage(page, exo, player, callbackType, store, playerField, holderReg, viewReg, callbackReg,
        uriField, requestField, holderRequest)
}

/** The role of each method of the app's player interface, by name and parameter types. */
internal fun playerRoles(owner: String, exo: ClassDef, player: ClassDef): Map<String, String> {
    val roles = mutableMapOf<String, String>()
    for ((marker, role) in ROLES) {
        val m = exo.methods.single { it.string(marker) }
        check(player.methods.any { it.name == m.name && it.parameterTypes == m.parameterTypes }) { "$owner: $role" }
        roles[m.name + m.parameterTypes.joinToString("")] = role
    }
    val rest = player.methods.filter { (it.name + it.parameterTypes.joinToString("")) !in roles.keys }
    check(rest.size == 1 && rest.single().parameterTypes.isEmpty() && rest.single().returnType == "V") {
        "$owner: release method not unique"
    }
    roles[rest.single().name] = "release"
    return roles
}

/** The bridge's implementations of the app's player interface (built, not yet added). */
internal fun BytecodePatchContext.buildPlayer(owner: String, bridgeType: String, exo: ClassDef, player: ClassDef): List<MutableMethod> {
    val bridge = classDefBy(bridgeType)
    val roles = playerRoles(owner, exo, player)
    val time = player.methods.single { roles[it.name + it.parameterTypes.joinToString("")] == "position" }.returnType
    val timeClass = classDefBy(time)
    val nanos = timeClass.fields.single { !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == "J" }
    check(timeClass.methods.any { it.name == "<init>" && it.parameterTypes.map { p -> p.toString() } == listOf("J") })

    val built = mutableListOf<MutableMethod>()
    for (m in player.methods) {
        val types = m.parameterTypes.map { it.toString() }
        val role = roles.getValue(m.name + m.parameterTypes.joinToString(""))
        val body = when (role) {
            "speed" -> "invoke-virtual {p0}, $bridgeType->speed()F\nmove-result v0\nreturn v0"
            "position" -> """
                invoke-virtual {p0}, $bridgeType->positionNanos()J
                move-result-wide v0
                new-instance v2, $time
                invoke-direct {v2, v0, v1}, $time-><init>(J)V
                return-object v2
            """.trimIndent()
            "pauseAt", "playAt", "seek" -> {
                check(types == listOf(time)) { "$owner: $role parameters" }
                "iget-wide v0, p1, $nanos\ninvoke-virtual {p0, v0, v1}, $bridgeType->$role(J)V\nreturn-void"
            }
            "setSpeed", "setVolume" -> {
                check(types == listOf("F")) { "$owner: $role parameters" }
                "invoke-virtual {p0, p1}, $bridgeType->$role(F)V\nreturn-void"
            }
            else -> {
                check(types.isEmpty() && m.returnType == "V") { "$owner: $role shape" }
                "invoke-virtual {p0}, $bridgeType->$role()V\nreturn-void"
            }
        }
        val words = 1 + types.sumOf { if (it == "J" || it == "D") 2 else 1 }
        val method = MutableMethod(ImmutableMethod(bridgeType, m.name,
            types.map { ImmutableMethodParameter(it, emptySet(), null) }, m.returnType,
            AccessFlags.PUBLIC.value or AccessFlags.FINAL.value, emptySet(), emptySet(), MutableMethodImplementation(3 + words)))
        method.addInstructions(0, body)
        check(bridge.methods.none { it.name == m.name && it.parameterTypes.map { p -> p.toString() } == types }) {
            "$owner: bridge already has ${m.name}"
        }
        built.add(method)
        println("$owner fingerprint player $role: 1 match (${m.name})")
    }
    return built
}

/** The four callback stubs of the bridge and their replacements (built, not yet swapped). */
internal fun BytecodePatchContext.buildCallbacks(owner: String, bridgeType: String, callbackType: String): List<Pair<Method, MutableMethod>> {
    val callback = classDefBy(callbackType)
    val methods = callback.methods.filter { !AccessFlags.STATIC.isSet(it.accessFlags) && it.name != "<init>" }
    val error = methods.single { it.string("Video playback error occurred.") }
    val stateChange = methods.single { it.parameterTypes.map { p -> p.toString() } == listOf("I") && it.returnType == "V" }
    val duration = methods.single { it.parameterTypes.size == 1 && it.parameterTypes[0].toString().startsWith("L") && it.returnType == "V" }
    val seekDone = methods.single { it.parameterTypes.isEmpty() && it.returnType == "V" && it != error }
    val time = duration.parameterTypes[0].toString()
    val viewClass = classDefBy(VIDEO_VIEW)
    val setSize = viewClass.methods.single {
        it.parameterTypes.map { p -> p.toString() } == listOf("I", "I") && it.returnType == "V" && it.name != "onMeasure"
    }
    val bridge = mutableClassDefBy(bridgeType)
    val pairs = mutableListOf<Pair<Method, MutableMethod>>()
    fun replace(name: String, types: List<String>, locals: Int, body: String) {
        val old = bridge.methods.single { it.name == name && it.parameterTypes.map { p -> p.toString() } == types }
        val words = types.sumOf { if (it == "J" || it == "D") 2 else 1 }
        val method = MutableMethod(ImmutableMethod(bridgeType, name,
            types.map { ImmutableMethodParameter(it, emptySet(), null) }, "V",
            AccessFlags.STATIC.value, emptySet(), emptySet(), MutableMethodImplementation(locals + words)))
        method.addInstructions(0, body.trimIndent())
        pairs.add(old to method)
    }
    replace("ready", listOf(OBJECT, OBJECT, "J", "I", "I"), 1, """
        check-cast p0, $VIDEO_VIEW
        invoke-virtual {p0, p4, p5}, $setSize
        new-instance v0, $time
        invoke-direct {v0, p2, p3}, $time-><init>(J)V
        check-cast p1, $callbackType
        invoke-virtual {p1, v0}, $duration
        return-void
    """)
    replace("state", listOf(OBJECT, "I"), 0, """
        check-cast p0, $callbackType
        invoke-virtual {p0, p1}, $stateChange
        return-void
    """)
    replace("error", listOf(OBJECT), 0, """
        check-cast p0, $callbackType
        invoke-virtual {p0}, $error
        return-void
    """)
    replace("seekDone", listOf(OBJECT), 0, """
        check-cast p0, $callbackType
        invoke-virtual {p0}, $seekDone
        return-void
    """)
    println("$owner fingerprint page callbacks: 1 match ($callbackType)")
    return pairs
}

/**
 * A private static method with one catch-all handler: [body] runs inside it, [handler] gets the exception in v0.
 * Built only; the caller adds it to the class.
 */
internal fun MutableClass.staticBridge(
    name: String, types: List<String>, result: String, locals: Int, body: String, handler: String,
): MutableMethod {
    check(methods.none { it.name == name })
    val registers = locals + types.size
    check(registers <= 16)
    val method = MutableMethod(ImmutableMethod(type, name,
        types.map { ImmutableMethodParameter(it, emptySet(), null) }, result,
        AccessFlags.PRIVATE.value or AccessFlags.STATIC.value, emptySet(), emptySet(), MutableMethodImplementation(registers)))
    method.addInstructionsWithLabels(0, body.trimIndent() + "\nmove-exception v0\n" + handler.trimIndent())
    val catchAt = method.code().indexOfFirst { it.opcode == Opcode.MOVE_EXCEPTION }
    method.implementation!!.apply {
        addCatch(THROWABLE, newLabelForIndex(0), newLabelForIndex(catchAt), newLabelForIndex(catchAt))
    }
    return method
}

internal fun Method.code() = implementation?.instructions?.toList().orEmpty()
internal fun Instruction.ref() = (this as? ReferenceInstruction)?.reference
internal fun Instruction.field() = ref() as? FieldReference
internal fun Method.string(value: String) = code().any { (it.ref() as? StringReference)?.string == value }
internal fun Method.resource(name: String) = code().any { (it as? WideLiteralInstruction)?.wideLiteral == browserResourceId(name) }
internal fun Instruction.arguments(): List<Int> = when (this) {
    is FiveRegisterInstruction -> listOf(registerC, registerD, registerE, registerF, registerG).take(registerCount)
    is RegisterRangeInstruction -> (startRegister until startRegister + registerCount).toList()
    else -> error("Video page bridge: expected an invoke, found $opcode")
}

internal fun BytecodePatchContext.mediaFingerprint(owner: String, label: String, predicate: (Method) -> Boolean): Method {
    val hits = mutableListOf<Method>()
    classDefForEach { it.methods.filterTo(hits, predicate) }
    check(hits.size == 1) { "$owner fingerprint $label: expected 1 match, got ${hits.size}" }
    return hits.single().also { println("$owner fingerprint $label: 1 match ($it)") }
}
