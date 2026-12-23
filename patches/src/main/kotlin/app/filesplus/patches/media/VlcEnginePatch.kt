package app.filesplus.patches.media

import app.filesplus.patches.misc.modKitIntegrationPatch
import app.filesplus.patches.settings.settingsInjectionPatch
import app.filesplus.patches.browse.browserResources
import app.filesplus.patches.shared.Constants
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

private const val OWNER = "VLC playback engine"
private const val VLC = "${Constants.EXT}media/vlc/"
private const val HOOKS = "${VLC}VlcHooks;"
private const val BRIDGE = "${VLC}VlcVideoBridge;"
private const val OBJECT = "Ljava/lang/Object;"
private const val STRING = "Ljava/lang/String;"
private const val THROWABLE = "Ljava/lang/Throwable;"

private val LIBRARIES = listOf("libc++_shared.so", "libvlc.so", "libvlcjni.so")
/** The app's ABI, and the emulator's in test bundles (built with -PvlcAbis). */
private val ABIS = listOf("armeabi-v7a", "x86_64")

private val vlcLibraries = resourcePatch {
    execute {
        val loader = object {}.javaClass.classLoader
        val bundled = ABIS.filter { loader.getResource("vlc/lib/$it/libvlc.so") != null }
        val app = listApkEntries("lib/").mapNotNull { it.split('/').getOrNull(1) }.toSet()
        // Libraries for any other ABI would make Android run the app in that ABI, without the app's own libraries.
        val wanted = bundled.filter { it in app || it == "x86_64" }
        check(wanted.isNotEmpty()) { "$OWNER: the app has no 32-bit ARM libraries (found $app)" }
        for (abi in wanted) for (library in LIBRARIES) {
            val file = get("lib/$abi/$library", false)
            file.parentFile.mkdirs()
            loader.getResourceAsStream("vlc/lib/$abi/$library")!!.use { input -> file.outputStream().use(input::copyTo) }
        }
        println("$OWNER: added libVLC for $wanted")
    }
}

val vlcEnginePatch = bytecodePatch(
    name = "VLC playback engine",
    description = "Plays videos larger than the device's decoders can handle (such as 4K) with libVLC, on the app's " +
        "own video page. Adds about 20 MB.",
    default = true,
) {
    compatibleWith(Constants.COMPATIBILITY_FILES)
    // The high-resolution patch passes on the player's error codes.
    dependsOn(modKitIntegrationPatch, settingsInjectionPatch, browserResources, highResolutionPlaybackPatch, vlcLibraries)

    execute {
        val found = findVideoPage(OWNER)
        val playerField = found.playerField
        val fileType = found.uriField.definingClass

        // The file's MIME type: the string the preview page factory checks for images.
        val factory = mediaFingerprint(OWNER, "preview page factory") {
            it.parameterTypes.size == 1 && it.parameterTypes[0] == found.requestField.definingClass &&
                it.code().any { op -> op.ref().toString() == found.page.definingClass }
        }
        val factoryCode = factory.code()
        val mimeField = factoryCode.indices.mapNotNull { i ->
            factoryCode[i].field()?.takeIf { it.definingClass == fileType && it.type == STRING &&
                factoryCode.getOrNull(i + 1)?.opcode?.name == "invoke-static" }
        }.distinct().let { check(it.size == 1) { "$OWNER: MIME field not unique: $it" }; it.single() }

        val setSize = classDefBy(VIDEO_VIEW).methods.single {
            it.parameterTypes.map { p -> p.toString() } == listOf("I", "I") && it.returnType == "V" && it.name != "onMeasure"
        }
        val error = classDefBy(found.callbackType).methods.single { it.string("Video playback error occurred.") }
        check(error.parameterTypes.isEmpty() && error.returnType == "V" &&
            error.implementation!!.registerCount >= 2) { "$OWNER: error callback shape" }
        check(listOf(found.holderReg, found.viewReg, found.callbackReg).all { it < 16 }) { "$OWNER: unsafe page registers" }

        val playerMethods = buildPlayer(OWNER, BRIDGE, found.exo, found.player)
        val callbacks = buildCallbacks(OWNER, BRIDGE, found.callbackType) + buildOriginalCalls(found)
        val pageOwner = mutableClassDefBy(found.page.definingClass)
        val pageMethod = pageOwner.methods.single { it.toString() == found.page.toString() }
        val installedMethod = mutableClassDefBy(HOOKS).methods.single { it.name == "installed" }

        // After the page stores its own player, a video page stores the bridge around it instead.
        val install = pageOwner.staticBridge("modKitVlcPlayer",
            listOf(playerField.definingClass, VIDEO_VIEW, found.callbackType), "V", 6, """
            iget-object v0, p0, ${found.holderRequest}
            if-eqz v0, :done
            iget-object v0, v0, ${found.requestField}
            if-eqz v0, :done
            iget-object v1, v0, $mimeField
            invoke-static {v1}, $HOOKS->wraps($STRING)Z
            move-result v1
            if-eqz v1, :done
            iget-object v4, v0, ${found.uriField}
            iget-object v5, p0, $playerField
            if-eqz v5, :done
            new-instance v1, $BRIDGE
            move-object v2, p1
            move-object v3, p2
            invoke-direct/range {v1 .. v5}, $BRIDGE-><init>(Landroid/view/SurfaceView;$OBJECT$STRING$OBJECT)V
            iput-object v1, p0, $playerField
            :done
            return-void
        """, """
            invoke-static {v0}, $HOOKS->hookError($THROWABLE)V
            return-void
        """)

        // Changes; everything stays inert until installed() returns true.
        val bridge = mutableClassDefBy(BRIDGE)
        for ((old, new) in callbacks) {
            bridge.methods.remove(old)
            bridge.methods.add(new)
        }
        bridge.interfaces.add(found.player.type)
        bridge.methods.addAll(playerMethods)

        pageOwner.methods.add(install)
        pageMethod.addInstructions(found.store + 1,
            "invoke-static {v${found.holderReg}, v${found.viewReg}, v${found.callbackReg}}, $install")

        mutableClassDefBy(VIDEO_VIEW).methods.single { it.toString() == setSize.toString() }.addInstructions(0,
            "invoke-static/range {p0 .. p2}, $HOOKS->onVideoSize(${OBJECT}II)V")

        val errorMethod = mutableClassDefBy(found.callbackType).methods.single { it.toString() == error.toString() }
        errorMethod.addInstructionsWithLabels(0, """
            invoke-static/range {p0 .. p0}, $HOOKS->takesError($OBJECT)Z
            move-result v0
            if-eqz v0, :page
            return-void
        """.trimIndent(), ExternalLabel("page", errorMethod.implementation!!.instructions[0]))

        installedMethod.addInstructions(0, "const/4 v0, 0x1\nreturn v0")
    }
}

/** The bridge's `original…` stubs and their replacements, which call the app's own player. */
private fun BytecodePatchContext.buildOriginalCalls(found: VideoPage): List<Pair<Method, MutableMethod>> {
    val roles = playerRoles(OWNER, found.exo, found.player)
    val bridge = mutableClassDefBy(BRIDGE)
    val type = found.player.type
    return found.player.methods.map { m ->
        val role = roles.getValue(m.name + m.parameterTypes.joinToString(""))
        val old = bridge.methods.single { it.name == "original" + role.replaceFirstChar(Char::uppercase) }
        val types = old.parameterTypes.map { it.toString() }
        val call = "$type->${m.name}(${m.parameterTypes.joinToString("")})${m.returnType}"
        val body = when (role) {
            "speed" -> "invoke-interface {p0}, $call\nmove-result v0\nreturn v0"
            "position" -> {
                val nanos = classDefBy(m.returnType).fields.single { !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == "J" }
                "invoke-interface {p0}, $call\nmove-result-object v0\niget-wide v0, v0, $nanos\nreturn-wide v0"
            }
            "pauseAt", "playAt", "seek" -> {
                val time = m.parameterTypes.single().toString()
                "new-instance v0, $time\ninvoke-direct {v0, p1, p2}, $time-><init>(J)V\n" +
                    "invoke-interface {p0, v0}, $call\nreturn-void"
            }
            "setSpeed", "setVolume" -> "invoke-interface {p0, p1}, $call\nreturn-void"
            else -> "invoke-interface {p0}, $call\nreturn-void"
        }
        val words = types.sumOf { if (it == "J" || it == "D") 2 else 1 }
        val new = MutableMethod(ImmutableMethod(BRIDGE, old.name,
            types.map { ImmutableMethodParameter(it, emptySet(), null) }, old.returnType,
            AccessFlags.STATIC.value, emptySet(), emptySet(), MutableMethodImplementation(2 + words)))
        new.addInstructions(0, "check-cast p0, $type\n$body")
        old to new
    }
}
