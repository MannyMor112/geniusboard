package app.geniusboard.patches.gboard

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.opcode
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.Opcode

private const val IMS_SUPERCLASS = "Landroid/inputmethodservice/InputMethodService;"

object InputMethodServiceOnCreateFingerprint : Fingerprint(
    name = "onCreate",
    returnType = "V",
    parameters = listOf(),
    custom = { _, classDef -> classDef.superclass == IMS_SUPERCLASS }
)

object InputMethodServiceOnCreateInputViewFingerprint : Fingerprint(
    name = "onCreateInputView",
    returnType = "Landroid/view/View;",
    parameters = listOf(),
    custom = { _, classDef -> classDef.superclass == IMS_SUPERCLASS }
)

object InputMethodServiceOnStartInputViewFingerprint : Fingerprint(
    name = "onStartInputView",
    returnType = "V",
    parameters = listOf("Landroid/view/inputmethod/EditorInfo;", "Z"),
    custom = { _, classDef -> classDef.superclass == IMS_SUPERCLASS }
)

object InputMethodServiceOnUpdateSelectionFingerprint : Fingerprint(
    name = "onUpdateSelection",
    returnType = "V",
    parameters = listOf("I", "I", "I", "I", "I", "I"),
    custom = { _, classDef -> classDef.superclass == IMS_SUPERCLASS }
)

object InputMethodServiceOnFinishInputFingerprint : Fingerprint(
    name = "onFinishInput",
    returnType = "V",
    parameters = listOf(),
    custom = { _, classDef -> classDef.superclass == IMS_SUPERCLASS }
)

object InputMethodServiceOnDestroyFingerprint : Fingerprint(
    name = "onDestroy",
    returnType = "V",
    parameters = listOf(),
    custom = { _, classDef -> classDef.superclass == IMS_SUPERCLASS }
)

object SettingsActivityOnCreateFingerprint : Fingerprint(
    definingClass = "Lcom/google/android/apps/inputmethod/latin/preference/SettingsActivity;",
    name = "onCreate",
    returnType = "V",
    parameters = listOf("Landroid/os/Bundle;")
)

object ApkSignatureCheckFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        string("APK is signed by unrecognized certificates: "),
        opcode(Opcode.THROW)
    )
)

object CandidatesHolderInitFingerprint : Fingerprint(
    definingClass = "Lcom/google/android/apps/inputmethod/latin/keyboard/widget/LatinFixedCountCandidatesHolderView;",
    name = "<init>",
    returnType = "V",
    parameters = listOf("Landroid/content/Context;", "Landroid/util/AttributeSet;")
)
