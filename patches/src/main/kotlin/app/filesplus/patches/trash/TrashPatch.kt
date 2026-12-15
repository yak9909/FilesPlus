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
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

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

        // The storage browser's "is hidden" test for file-system entries is `file.getPath().contains("/.")`, so the
        // whole trash (below `.FilesPlus`) looked empty while "Show hidden files" was off. Swap that one call for a
        // static with the same registers and result.
        val filters = mutableListOf<Method>()
        classDefForEach { cls ->
            cls.methods.filterTo(filters) { m ->
                m.implementation?.instructions?.any {
                    ((it as? ReferenceInstruction)?.reference as? StringReference)?.string ==
                        "Invalid filter for file system documents: %s"
                } == true
            }
        }
        check(filters.size == 1) { "File-system filter: expected 1 match, got ${filters.size}" }
        val filterClass = mutableClassDefBy(filters.single().definingClass)
        val filter = filterClass.methods.single { it.toString() == filters.single().toString() }
        val code = filter.implementation!!.instructions.toList()
        fun Instruction.method() = (this as? ReferenceInstruction)?.reference as? MethodReference
        // R8 loads "/." once at the top of the method and both branches (document URIs, files) reuse the register.
        val slashDot = code.filter {
            ((it as? ReferenceInstruction)?.reference as? StringReference)?.string == "/."
        }.map { (it as OneRegisterInstruction).registerA }.toSet()
        val calls = code.indices.filter { i ->
            val ref = code[i].method() ?: return@filter false
            ref.definingClass == "Ljava/lang/String;" && ref.name == "contains" &&
                (code[i] as? Instruction35c)?.registerD in slashDot &&
                (maxOf(0, i - 4) until i).any { j ->
                    code[j].method()?.let { it.definingClass == "Ljava/io/File;" && it.name == "getPath" } == true
                }
        }
        check(calls.size == 1) { "Hidden-path test: expected 1 match, got ${calls.size}" }
        val call = code[calls.single()] as Instruction35c
        check(call.opcode == Opcode.INVOKE_VIRTUAL && call.registerCount == 2)
        filter.replaceInstruction(calls.single(), "invoke-static {v${call.registerC}, v${call.registerD}}, " +
            "$HOOK->hiddenPathContains(Ljava/lang/String;Ljava/lang/CharSequence;)Z")
        println("Trash fingerprint hidden-path test: 1 match ($filter @${calls.single()})")

        mutableClassDefBy(HOOK).methods.single { it.name == "installed" }
            .addInstructions(0, "const/4 v0, 0x1\nreturn v0")
    }
}
