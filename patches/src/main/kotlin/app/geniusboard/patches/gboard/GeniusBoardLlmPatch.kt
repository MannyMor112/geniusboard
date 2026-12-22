package app.geniusboard.patches.gboard

import app.geniusboard.patches.gboard.Constants.COMPATIBILITY_GBOARD
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction

private const val HOOK_CLASS = "Lapp/geniusboard/extension/GeniusBoardHook;"

@Suppress("unused")
val geniusBoardLlmPatch = patch(
    name = "GeniusBoard LLM",
    description = "Adds a local LLM autocomplete and autocorrect strip (OpenAI, Gemini, Claude) and settings UI to Gboard.",
    default = true
) {
    compatibleWith(COMPATIBILITY_GBOARD)

    extendWith("extensions/gboard.mpe")

    execute {
        // Allow localhost HTTP traffic (http://127.0.0.1:<port>) to the Termux/proot LLM daemon.
        resourceXml("AndroidManifest.xml").use { manifest ->
            manifest.elements("application").firstOrNull()
                ?.setAttribute("android:usesCleartextTraffic", "true")
        }

        // 1. onCreate()
        InputMethodServiceOnCreateFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p0 }, $HOOK_CLASS->onServiceCreate(Landroid/inputmethodservice/InputMethodService;)V
            """
        )

        // 2. onCreateInputView(): wrap every return-object with GeniusBoardHook.wrapInputView(this, view)
        InputMethodServiceOnCreateInputViewFingerprint.method.apply {
            val returnIndices = implementation!!.instructions
                .withIndex()
                .filter { it.value.opcode == Opcode.RETURN_OBJECT }
                .map { it.index }
                .reversed()

            for (idx in returnIndices) {
                val reg = (implementation!!.instructions[idx] as OneRegisterInstruction).registerA
                addInstructions(
                    idx,
                    """
                        invoke-static { p0, v$reg }, $HOOK_CLASS->wrapInputView(Landroid/inputmethodservice/InputMethodService;Landroid/view/View;)Landroid/view/View;
                        move-result-object v$reg
                    """
                )
            }
        }

        // 3. onStartInputView(EditorInfo, boolean)
        InputMethodServiceOnStartInputViewFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p0, p1, p2 }, $HOOK_CLASS->onStartInputView(Landroid/inputmethodservice/InputMethodService;Landroid/view/inputmethod/EditorInfo;Z)V
            """
        )

        // 4. onUpdateSelection(int, int, int, int, int, int)
        InputMethodServiceOnUpdateSelectionFingerprint.method.addInstructions(
            0,
            """
                invoke-static/range { p0 .. p6 }, $HOOK_CLASS->onUpdateSelection(Landroid/inputmethodservice/InputMethodService;IIIIII)V
            """
        )

        // 5. onFinishInput()
        InputMethodServiceOnFinishInputFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p0 }, $HOOK_CLASS->onFinishInput(Landroid/inputmethodservice/InputMethodService;)V
            """
        )

        // 6. onDestroy()
        InputMethodServiceOnDestroyFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p0 }, $HOOK_CLASS->onServiceDestroy(Landroid/inputmethodservice/InputMethodService;)V
            """
        )

        // 7. SettingsActivity.onCreate(Bundle) -> inject GeniusBoard settings button
        SettingsActivityOnCreateFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p0 }, $HOOK_CLASS->onSettingsActivityCreate(Landroid/app/Activity;)V
            """
        )

        // 8. Bypass Gboard's internal APK signing certificate check so re-signed builds run cleanly
        ApkSignatureCheckFingerprint.method.replaceInstruction(
            ApkSignatureCheckFingerprint.instructionMatches.last().index,
            "return-void"
        )
    }
}
