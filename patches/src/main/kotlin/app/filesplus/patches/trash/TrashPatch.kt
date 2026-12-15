package app.filesplus.patches.trash

import app.filesplus.patches.browse.afterBrowserMethod
import app.filesplus.patches.browse.browserResourceId
import app.filesplus.patches.browse.browserResources
import app.filesplus.patches.clip.clipboardPatch
import app.filesplus.patches.misc.modKitIntegrationPatch
import app.filesplus.patches.screens.openStackPatch
import app.filesplus.patches.settings.settingsInjectionPatch
import app.filesplus.patches.shared.Constants
import app.filesplus.patches.smb.smbStorageRootsPatch
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction

private const val HOOK = "${Constants.EXT}trash/TrashHooks;"
private const val MENU = "Landroid/view/Menu;"
private const val INFLATER = "Landroid/view/MenuInflater;"

private fun Method.resource(value: String) = implementation?.instructions?.any {
    (it as? WideLiteralInstruction)?.wideLiteral == browserResourceId(value)
} == true

/**
 * DESIGN 5.12.5 (option C): an entry on the app's trash screen that opens `.FilesPlus/trash` in the storage browser,
 * where the FilesPlus trash can be restored and deleted by operation folder. The read-only rule for `.FilesPlus` and
 * the menu items ride on the SMB and clipboard hooks, so both are required.
 */
@Suppress("unused")
val trashPatch = bytecodePatch(
    name = "FilesPlus trash",
    description = "Shows the FilesPlus trash (folders deleted from the folder tabs, sources of moves) in the storage " +
        "browser, with restore, permanent delete and expiry.",
    default = true,
) {
    compatibleWith(Constants.COMPATIBILITY_FILES)
    dependsOn(modKitIntegrationPatch, settingsInjectionPatch, openStackPatch, smbStorageRootsPatch, clipboardPatch,
        browserResources)

    execute {
        val hits = mutableListOf<Method>()
        classDefForEach { cls ->
            cls.methods.filterTo(hits) { it.parameterTypes.map(CharSequence::toString) == listOf(MENU, INFLATER) &&
                it.resource("menu/trash_menu_v2") }
        }
        check(hits.size == 1) { "Trash screen menu creator: expected 1 match, got ${hits.size}" }
        val method = hits.single()
        println("Trash fingerprint trash screen menu creator: 1 match ($method)")
        val screen = mutableClassDefBy(method.definingClass)
        val target = screen.methods.single { it.toString() == method.toString() }
        screen.afterBrowserMethod(target, "invoke-static {p1}, $HOOK->trashScreenMenu($MENU)V", HOOK)

        mutableClassDefBy(HOOK).methods.single { it.name == "installed" }
            .addInstructions(0, "const/4 v0, 0x1\nreturn v0")
    }
}
