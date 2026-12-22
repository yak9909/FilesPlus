package app.filesplus.patches.media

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
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val OWNER = "GIF as video"
private const val GIF = "${Constants.EXT}media/gif/"
private const val HOOKS = "${GIF}GifHooks;"
private const val BRIDGE = "${GIF}GifVideoBridge;"
private const val SURFACE_VIEW = "Landroid/view/SurfaceView;"
private const val VIEW = "Landroid/view/View;"
private const val OBJECT = "Ljava/lang/Object;"
private const val STRING = "Ljava/lang/String;"
private const val THROWABLE = "Ljava/lang/Throwable;"
private const val AUDIO_MANAGER = "Landroid/media/AudioManager;"
private const val FOCUS_LISTENER = "Landroid/media/AudioManager\$OnAudioFocusChangeListener;"
private const val REQUEST_FOCUS = "$AUDIO_MANAGER->requestAudioFocus(${FOCUS_LISTENER}II)I"

val gifAsVideoPatch = bytecodePatch(
    name = "GIF as video",
    description = "Opens animated GIFs on the preview's video page, with the seek bar, play/pause and speed.",
    default = true,
) {
    compatibleWith(Constants.COMPATIBILITY_FILES)
    dependsOn(modKitIntegrationPatch, settingsInjectionPatch, browserResources)

    execute {
        // 1. The video page's view creation and its two native players.
        val found = findVideoPage(OWNER)
        val page = found.page
        val playerType = found.player.type
        val callbackType = found.callbackType
        val store = found.store
        val playerField = found.playerField
        val (holderReg, viewReg, callbackReg) = Triple(found.holderReg, found.viewReg, found.callbackReg)
        val uriField = found.uriField
        val fileType = uriField.definingClass
        val requestField = found.requestField
        val holderRequest = found.holderRequest

        // 2. The preview page factory: image check, then the video page.
        val factory = mediaFingerprint(OWNER, "preview page factory") {
            it.parameterTypes.size == 1 && it.parameterTypes[0] == requestField.definingClass &&
                it.code().any { op -> op.opcode == Opcode.NEW_INSTANCE && (op.ref() as? TypeReference)?.type == page.definingClass }
        }
        val factoryCode = factory.code()
        val imagePage = mediaFingerprint(OWNER, "image page view") {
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
        val playerMethods = buildPlayer(OWNER, BRIDGE, found.exo, found.player)
        val callbacks = buildCallbacks(OWNER, BRIDGE, callbackType)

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
        val frames = mediaFingerprint(OWNER, "scrub frame request") {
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
        mediaFingerprint(OWNER, if (forward) "double-tap forward" else "double-tap rewind") { it.string(marker) } to forward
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

