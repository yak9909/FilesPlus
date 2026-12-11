package app.filesplus.patches.media

import app.filesplus.patches.browse.browserResourceId
import app.filesplus.patches.browse.browserResources
import app.filesplus.patches.misc.modKitIntegrationPatch
import app.filesplus.patches.settings.settingsInjectionPatch
import app.filesplus.patches.shared.Constants
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

private const val GIF = "${Constants.EXT}media/gif/"
private const val HOOKS = "${GIF}GifHooks;"
private const val BRIDGE = "${GIF}GifVideoBridge;"
private const val SURFACE_VIEW = "Landroid/view/SurfaceView;"
private const val VIDEO_VIEW = "Lcom/google/android/apps/nbu/files/mediaconsumption/videoplayer/VideoPlayerView;"
private const val VIEW = "Landroid/view/View;"
private const val OBJECT = "Ljava/lang/Object;"
private const val STRING = "Ljava/lang/String;"
private const val THROWABLE = "Ljava/lang/Throwable;"
private const val URI_PARSE = "Landroid/net/Uri;->parse(Ljava/lang/String;)Landroid/net/Uri;"
private const val AUDIO_MANAGER = "Landroid/media/AudioManager;"
private const val FOCUS_LISTENER = "Landroid/media/AudioManager\$OnAudioFocusChangeListener;"
private const val REQUEST_FOCUS = "$AUDIO_MANAGER->requestAudioFocus(${FOCUS_LISTENER}II)I"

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

val gifAsVideoPatch = bytecodePatch(
    name = "GIF as video",
    description = "Opens animated GIFs on the preview's video page, with the seek bar, play/pause and speed.",
    default = true,
) {
    compatibleWith(Constants.COMPATIBILITY_FILES)
    dependsOn(modKitIntegrationPatch, settingsInjectionPatch, browserResources)

    execute {
        // 1. The video page's view creation and its two native players.
        val page = gifFingerprint("video page view") {
            it.returnType == VIEW && it.parameterTypes.size == 3 && it.string("onPlayerViewClicked") &&
                it.resource("layout/video_preview_item_fragment")
        }
        val pageCode = page.code()
        val inits = pageCode.indices.filter { i ->
            val ref = pageCode[i].ref() as? MethodReference
            ref != null && ref.name == "<init>" && pageCode[i].opcode.let { it == Opcode.INVOKE_DIRECT || it == Opcode.INVOKE_DIRECT_RANGE } &&
                ref.parameterTypes.map { p -> p.toString() }.contains(VIDEO_VIEW)
        }
        check(inits.size == 2) { "GIF as video: expected 2 native players, got ${inits.size}" }
        val exoIndex = inits.single { classDefBy((pageCode[it].ref() as MethodReference).definingClass).methods
            .any { m -> m.string("getPosition() should be called when player is initialized.") } }
        val exoInit = pageCode[exoIndex].ref() as MethodReference
        val exo = classDefBy(exoInit.definingClass)
        val playerType = exo.interfaces.single()
        val player = classDefBy(playerType)
        check(AccessFlags.INTERFACE.isSet(player.accessFlags) && player.methods.count() == 11) {
            "GIF as video: player interface changed"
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
            "GIF as video: player constructor registers differ"
        }
        val store = pageCode.indices.single {
            pageCode[it].opcode == Opcode.IPUT_OBJECT && pageCode[it].field()?.type == playerType
        }
        val playerField = pageCode[store].field()!!
        val holderReg = (pageCode[store] as TwoRegisterInstruction).registerB
        check(store > inits.max()) { "GIF as video: player stored before it is built" }

        // The page's file: holder -> request -> file proto; the URI string is what the natives parse.
        val parse = pageCode.indices.filter { pageCode[it].ref().toString() == URI_PARSE }
        check(parse.size == 2) { "GIF as video: expected 2 URI parses" }
        val uriField = pageCode[parse[0] - 1].field()!!
        check(pageCode[parse[1] - 1].field() == uriField && uriField.type == STRING) { "GIF as video: URI field changed" }
        val fileType = uriField.definingClass
        val requestField = pageCode.mapNotNull { it.field() }.distinct().single { it.type == fileType && it.definingClass != fileType }
        val holderRequest = pageCode.mapNotNull { it.field() }.distinct()
            .single { it.definingClass == playerField.definingClass && it.type == requestField.definingClass }

        // 2. The preview page factory: image check, then the video page.
        val factory = gifFingerprint("preview page factory") {
            it.parameterTypes.size == 1 && it.parameterTypes[0] == requestField.definingClass &&
                it.code().any { op -> op.opcode == Opcode.NEW_INSTANCE && (op.ref() as? TypeReference)?.type == page.definingClass }
        }
        val factoryCode = factory.code()
        val imagePage = gifFingerprint("image page view") {
            it.returnType == VIEW && it.parameterTypes.size == 3 && it.resource("layout/image_preview")
        }.definingClass
        val imageNew = factoryCode.indices.single {
            factoryCode[it].opcode == Opcode.NEW_INSTANCE && (factoryCode[it].ref() as TypeReference).type == imagePage
        }
        check(imageNew >= 4 && factoryCode[imageNew - 1].opcode == Opcode.IF_EQZ &&
            factoryCode[imageNew - 2].opcode == Opcode.MOVE_RESULT &&
            factoryCode[imageNew - 3].opcode == Opcode.INVOKE_STATIC &&
            factoryCode[imageNew - 4].opcode == Opcode.IGET_OBJECT) { "GIF as video: image branch changed" }
        val mimeField = factoryCode[imageNew - 4].field()!!
        check(mimeField.definingClass == fileType && mimeField.type == STRING) { "GIF as video: MIME field changed" }
        val mimeReg = (factoryCode[imageNew - 4] as TwoRegisterInstruction).registerA
        check(factoryCode[imageNew - 3].arguments() == listOf(mimeReg)) { "GIF as video: image check register changed" }
        val resultReg = (factoryCode[imageNew - 2] as OneRegisterInstruction).registerA
        val videoNew = factoryCode.indices.single {
            factoryCode[it].opcode == Opcode.NEW_INSTANCE && (factoryCode[it].ref() as TypeReference).type == page.definingClass
        }
        val videoStart = if (factoryCode[videoNew - 1].opcode == Opcode.SGET_OBJECT) videoNew - 1 else videoNew
        val requestReg = factory.implementation!!.registerCount - 1
        check(listOf(mimeReg, resultReg, requestReg).all { it < 16 } && requestReg !in listOf(mimeReg, resultReg)) {
            "GIF as video: unsafe factory registers"
        }
        check(factoryCode.subList(0, imageNew).none { (it as? OneRegisterInstruction)?.registerA == requestReg &&
            it.opcode != Opcode.IF_EQZ && it.opcode != Opcode.IF_NEZ }) { "GIF as video: request register reused" }

        // Everything below is looked up and built before anything is changed (a failure here leaves the app as it
        // was); the changes come last, and the installed() flag that both runtime entry points check comes after them.
        check(listOf(holderReg, viewReg, callbackReg).all { it < 16 }) { "GIF as video: unsafe page registers" }
        val factoryOwner = mutableClassDefBy(factory.definingClass)
        val factoryMethod = factoryOwner.methods.single { it.toString() == factory.toString() }
        val pageOwner = mutableClassDefBy(page.definingClass)
        val pageMethod = pageOwner.methods.single { it.toString() == page.toString() }
        val installedMethod = mutableClassDefBy(HOOKS).methods.single {
            it.name == "installed" && it.parameterTypes.isEmpty() && it.returnType == "Z"
        }
        val playerMethods = buildPlayer(exo, player)
        val callbacks = buildCallbacks(callbackType)

        // The page's holder asks for transient audio focus when playback starts, which pauses the user's music.
        // A GIF is silent: on a GIF page the request is answered "granted" without asking.
        val holderOwner = mutableClassDefBy(playerField.definingClass)
        val focusMethod = holderOwner.methods.filter { m -> m.code().any { it.ref().toString() == REQUEST_FOCUS } }
            .let { check(it.size == 1) { "GIF as video: expected 1 audio focus request, got ${it.size}" }; it.single() }
        val focusCode = focusMethod.code()
        val focusAt = focusCode.indices.single { focusCode[it].ref().toString() == REQUEST_FOCUS }
        check(focusCode[focusAt].opcode == Opcode.INVOKE_VIRTUAL) { "GIF as video: audio focus call changed" }
        check(!AccessFlags.STATIC.isSet(focusMethod.accessFlags)) { "GIF as video: audio focus method is static" }
        val focusArgs = focusCode[focusAt].arguments()
        val focusThis = focusMethod.implementation!!.registerCount - 1 -
            focusMethod.parameterTypes.sumOf { p -> if (p.toString() == "J" || p.toString() == "D") 2 else 1 }
        check((focusArgs + focusThis).all { it < 16 } && focusArgs.size == 4) { "GIF as video: unsafe audio focus registers" }
        println("GIF as video fingerprint audio focus: 1 match ($focusMethod)")
        val focus = holderOwner.staticBridge("modKitGifAudioFocus",
            listOf(AUDIO_MANAGER, FOCUS_LISTENER, "I", "I", playerField.definingClass), "I", 1, """
            iget-object v0, p4, $playerField
            instance-of v0, v0, $BRIDGE
            if-eqz v0, :ask
            const/4 v0, 0x1
            return v0
            :ask
            invoke-virtual {p0, p1, p2, p3}, $REQUEST_FOCUS
            move-result v0
            return v0
        """, """
            invoke-static {v0}, $HOOKS->hookError($THROWABLE)V
            invoke-virtual {p0, p1, p2, p3}, $REQUEST_FOCUS
            move-result v0
            return v0
        """)

        val route = factoryOwner.staticBridge("modKitGifRoute", listOf(requestField.definingClass, STRING), "Z", 1, """
            iget-object v0, p0, $requestField
            if-eqz v0, :no
            iget-object v0, v0, $uriField
            invoke-static {p1, v0}, $HOOKS->shouldPlayAsVideo($STRING$STRING)Z
            move-result v0
            return v0
            :no
            const/4 v0, 0x0
            return v0
        """, """
            invoke-static {v0}, $HOOKS->hookError($THROWABLE)V
            const/4 v0, 0x0
            return v0
        """)
        // The player: after the page stores its native player, a GIF page stores the bridge instead.
        val install = pageOwner.staticBridge("modKitGifPlayer",
            listOf(playerField.definingClass, VIDEO_VIEW, callbackType), "V", 2, """
            iget-object v0, p0, $holderRequest
            if-eqz v0, :done
            iget-object v0, v0, $requestField
            if-eqz v0, :done
            iget-object v1, v0, $mimeField
            invoke-static {v1}, $HOOKS->isGifPage($STRING)Z
            move-result v1
            if-eqz v1, :done
            iget-object v0, v0, $uriField
            new-instance v1, $BRIDGE
            invoke-direct {v1, p1, p2, v0}, $BRIDGE-><init>($SURFACE_VIEW$OBJECT$STRING)V
            iput-object v1, p0, $playerField
            :done
            return-void
        """, """
            invoke-static {v0}, $HOOKS->hookError($THROWABLE)V
            return-void
        """)

        // Short GIFs: the page's double-tap callbacks ignore a skip that crosses either end, so a GIF page's skip is
        // shortened to what is left (G3). The callback class also serves audio previews: the helper checks the holder.
        val time = playerMethods.single { it.parameterTypes.isEmpty() && it.returnType.startsWith("L") }.returnType
        val skips = buildSkips(playerField, time)
        // The seek bar's frame thumbnails: the native retriever cannot read GIFs, so GIF pages make no request.
        val frames = gifFingerprint("scrub frame request") {
            it.returnType == "V" && it.parameterTypes.map { p -> p.toString() } == listOf("Landroid/net/Uri;", time) &&
                it.string("The position shouldn't be negative.")
        }
        check(frames.implementation!!.registerCount > 3) { "GIF as video: frame request has no free register" }
        val framesMethod = mutableClassDefBy(frames.definingClass).methods.single { it.toString() == frames.toString() }

        // 3. Changes, in an order where each step is harmless without the next: the bridge class (unused until the
        // page stores it), the page's player install and the factory's route (both inert until installed()).
        val bridge = mutableClassDefBy(BRIDGE)
        for ((old, new) in callbacks) {
            bridge.methods.remove(old)
            bridge.methods.add(new)
        }
        bridge.interfaces.add(playerType)
        bridge.methods.addAll(playerMethods)

        pageOwner.methods.add(install)
        pageMethod.addInstructions(store + 1,
            "invoke-static {v$holderReg, v$viewReg, v$callbackReg}, $install")

        // Inert until a page stores the bridge.
        holderOwner.methods.add(focus)
        holderOwner.methods.single { it.toString() == focusMethod.toString() }.replaceInstruction(focusAt,
            "invoke-static {${(focusArgs + focusThis).joinToString { "v$it" }}}, $focus")

        // Inert until a page stores the bridge (the helpers keep the skip otherwise).
        for (skip in skips) {
            skip.owner.methods.add(skip.helper)
            skip.callback.addInstructions(0, """
                invoke-static/range {p0 .. p1}, ${skip.helper}
                move-result-object p1
            """.trimIndent())
        }
        // Inert until a bridge registers its URI.
        framesMethod.addInstructionsWithLabels(0, """
            invoke-static/range {p1 .. p1}, ${GIF}GifSeek;->isGifUri($OBJECT)Z
            move-result v0
            if-eqz v0, :frames
            return-void
        """.trimIndent(), ExternalLabel("frames", framesMethod.implementation!!.instructions[0]))

        factoryOwner.methods.add(route)
        factoryMethod.addInstructionsWithLabels(imageNew, """
            invoke-static {v$requestReg, v$mimeReg}, $route
            move-result v$resultReg
            if-nez v$resultReg, :gif
        """.trimIndent(), ExternalLabel("gif", factoryMethod.implementation!!.instructions[videoStart]))

        installedMethod.addInstructions(0, "const/4 v0, 0x1\nreturn v0")
    }
}

/** The bridge's implementations of the app's player interface (built, not yet added). */
private fun BytecodePatchContext.buildPlayer(exo: ClassDef, player: ClassDef): List<MutableMethod> {
    val bridge = classDefBy(BRIDGE)
    val roles = mutableMapOf<String, String>()
    for ((marker, role) in ROLES) {
        val m = exo.methods.single { it.string(marker) }
        check(player.methods.any { it.name == m.name && it.parameterTypes == m.parameterTypes }) { "GIF as video: $role" }
        roles[m.name + m.parameterTypes.joinToString("")] = role
    }
    val rest = player.methods.filter { (it.name + it.parameterTypes.joinToString("")) !in roles.keys }
    check(rest.size == 1 && rest.single().parameterTypes.isEmpty() && rest.single().returnType == "V") {
        "GIF as video: release method not unique"
    }
    roles[rest.single().name] = "release"
    val time = player.methods.single { roles[it.name + it.parameterTypes.joinToString("")] == "position" }.returnType
    val timeClass = classDefBy(time)
    val nanos = timeClass.fields.single { !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == "J" }
    check(timeClass.methods.any { it.name == "<init>" && it.parameterTypes.map { p -> p.toString() } == listOf("J") })

    val built = mutableListOf<MutableMethod>()
    for (m in player.methods) {
        val types = m.parameterTypes.map { it.toString() }
        val role = roles.getValue(m.name + m.parameterTypes.joinToString(""))
        val body = when (role) {
            "speed" -> "invoke-virtual {p0}, $BRIDGE->speed()F\nmove-result v0\nreturn v0"
            "position" -> """
                invoke-virtual {p0}, $BRIDGE->positionNanos()J
                move-result-wide v0
                new-instance v2, $time
                invoke-direct {v2, v0, v1}, $time-><init>(J)V
                return-object v2
            """.trimIndent()
            "pauseAt", "playAt", "seek" -> {
                check(types == listOf(time)) { "GIF as video: $role parameters" }
                "iget-wide v0, p1, $nanos\ninvoke-virtual {p0, v0, v1}, $BRIDGE->$role(J)V\nreturn-void"
            }
            "setSpeed", "setVolume" -> {
                check(types == listOf("F")) { "GIF as video: $role parameters" }
                "invoke-virtual {p0, p1}, $BRIDGE->$role(F)V\nreturn-void"
            }
            else -> {
                check(types.isEmpty() && m.returnType == "V") { "GIF as video: $role shape" }
                "invoke-virtual {p0}, $BRIDGE->$role()V\nreturn-void"
            }
        }
        val words = 1 + types.sumOf { if (it == "J" || it == "D") 2 else 1 }
        val method = MutableMethod(ImmutableMethod(BRIDGE, m.name,
            types.map { ImmutableMethodParameter(it, emptySet(), null) }, m.returnType,
            AccessFlags.PUBLIC.value or AccessFlags.FINAL.value, emptySet(), emptySet(), MutableMethodImplementation(3 + words)))
        method.addInstructions(0, body)
        check(bridge.methods.none { it.name == m.name && it.parameterTypes.map { p -> p.toString() } == types }) {
            "GIF as video: bridge already has ${m.name}"
        }
        built.add(method)
        println("GIF as video fingerprint player $role: 1 match (${m.name})")
    }
    return built
}

private class Skip(val owner: MutableClass, val callback: MutableMethod, val helper: MutableMethod)

/**
 * The page's double-tap callbacks (forward, rewind; found by their "videoPlayer is null" logs) and, for each, a
 * helper that returns the skip a GIF page can use ([BRIDGE]`.skipNanos`) or the given one (built, not yet added).
 */
private fun BytecodePatchContext.buildSkips(playerField: FieldReference, time: String): List<Skip> {
    val markers = linkedMapOf(
        "fastForward is called when videoPlayer is null." to true,
        "rewind is called when videoPlayer is null." to false,
    )
    val found = markers.map { (marker, forward) ->
        gifFingerprint(if (forward) "double-tap forward" else "double-tap rewind") { it.string(marker) } to forward
    }
    val ownerType = found.map { it.first.definingClass }.distinct().single()
    val owner = mutableClassDefBy(ownerType)
    val target = owner.fields.single { !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == OBJECT }
    val nanos = classDefBy(time).fields.single { !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == "J" }
    val holder = playerField.definingClass
    return found.map { (method, forward) ->
        check(!AccessFlags.STATIC.isSet(method.accessFlags) && method.returnType == "Z" &&
            method.parameterTypes.map { it.toString() } == listOf(time)) { "GIF as video: double-tap callback shape" }
        val callback = owner.methods.single { it.toString() == method.toString() }
        val helper = owner.staticBridge(if (forward) "modKitGifForward" else "modKitGifRewind",
            listOf(ownerType, time), time, 4, """
            iget-object v0, p0, $target
            instance-of v1, v0, $holder
            if-eqz v1, :keep
            check-cast v0, $holder
            iget-object v0, v0, $playerField
            instance-of v1, v0, $BRIDGE
            if-eqz v1, :keep
            check-cast v0, $BRIDGE
            iget-wide v1, p1, $nanos
            const/4 v3, ${if (forward) "0x1" else "0x0"}
            invoke-virtual {v0, v1, v2, v3}, $BRIDGE->skipNanos(JZ)J
            move-result-wide v1
            new-instance v0, $time
            invoke-direct {v0, v1, v2}, $time-><init>(J)V
            return-object v0
            :keep
            return-object p1
        """, """
            invoke-static {v0}, $HOOKS->hookError($THROWABLE)V
            return-object p1
        """)
        Skip(owner, callback, helper)
    }
}

/** The four callback stubs of the bridge and their replacements (built, not yet swapped). */
private fun BytecodePatchContext.buildCallbacks(callbackType: String): List<Pair<Method, MutableMethod>> {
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
    val bridge = mutableClassDefBy(BRIDGE)
    val pairs = mutableListOf<Pair<Method, MutableMethod>>()
    fun replace(name: String, types: List<String>, locals: Int, body: String) {
        val old = bridge.methods.single { it.name == name && it.parameterTypes.map { p -> p.toString() } == types }
        val words = types.sumOf { if (it == "J" || it == "D") 2 else 1 }
        val method = MutableMethod(ImmutableMethod(BRIDGE, name,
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
    println("GIF as video fingerprint page callbacks: 1 match ($callbackType)")
    return pairs
}

/**
 * A private static method with one catch-all handler: [body] runs inside it, [handler] gets the exception in v0.
 * Built only; the caller adds it to the class.
 */
private fun MutableClass.staticBridge(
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

private fun Method.code() = implementation?.instructions?.toList().orEmpty()
private fun Instruction.ref() = (this as? ReferenceInstruction)?.reference
private fun Instruction.field() = ref() as? FieldReference
private fun Method.string(value: String) = code().any { (it.ref() as? StringReference)?.string == value }
private fun Method.resource(name: String) = code().any { (it as? WideLiteralInstruction)?.wideLiteral == browserResourceId(name) }
private fun Instruction.arguments(): List<Int> = when (this) {
    is FiveRegisterInstruction -> listOf(registerC, registerD, registerE, registerF, registerG).take(registerCount)
    is RegisterRangeInstruction -> (startRegister until startRegister + registerCount).toList()
    else -> error("GIF as video: expected an invoke, found $opcode")
}

private fun BytecodePatchContext.gifFingerprint(label: String, predicate: (Method) -> Boolean): Method {
    val hits = mutableListOf<Method>()
    classDefForEach { it.methods.filterTo(hits, predicate) }
    check(hits.size == 1) { "GIF as video fingerprint $label: expected 1 match, got ${hits.size}" }
    return hits.single().also { println("GIF as video fingerprint $label: 1 match ($it)") }
}
