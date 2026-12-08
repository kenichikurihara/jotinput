module jotinput/ime_os_subtype_sync

open util/boolean

/**
 * Formal Alloy 6 Specification for JotInput OS Subtype Metadata & Bidirectional
 * Synchronization (BC-7: ImeSubtypeDecisionModel).
 *
 * Verifies:
 * 1. Totality of all 3 DMN decision tables (InitialMode, OsSubtypeChange, ModeToOsSubtypeSync).
 * 2. AsciiForcedFieldAlwaysResolvesQwerty: password / IME_FLAG_FORCE_ASCII fields always open in
 *    QWERTY without overwriting saved mode, and ignore ja_JP subtype callbacks.
 * 3. NoPingPongLoopOnOsSubtypeSync: syncing user mode -> OS subtype never triggers a reverse
 *    mode switch when Android echoes onCurrentInputMethodSubtypeChanged.
 * 4. TemporaryOverlayNeverTriggersOsSync: QWERTY_SYMBOLS and NUMBER overlays never trigger OS
 *    switchInputMethod calls.
 * 5. DisabledTargetSubtypeNeverSynced: never requests OS switch to a disabled subtype.
 * 6. SingleSubtypeRespectsSavedMode & DualEnabledOsSubtypeAuthoritative.
 * 7. ManifestSatisfiesAndroidEnglishAsciiKeyboardContract: method.xml satisfies AOSP's
 *    mAsciiCapableEnabledImis requirements (allowing Gboard to be turned off).
 */

abstract sig SubtypeKind {}
one sig SubtypeJa, SubtypeEnQwerty, SubtypeNone extends SubtypeKind {}

abstract sig KeyboardMode {}
one sig ModeKana, ModeQwerty, ModeQwertySymbols, ModeNumber extends KeyboardMode {}

abstract sig PrimaryMode {}
one sig PrimaryKana, PrimaryQwerty extends PrimaryMode {}

abstract sig SubtypeModeAttr {}
one sig XmlModeKeyboard, XmlModeVoice extends SubtypeModeAttr {}

abstract sig DeclaredManifestSubtype {
    isEnglish: one Bool,
    isJapanese: one Bool,
    xmlMode: one SubtypeModeAttr,
    isAsciiCapable: one Bool,
    isAuxiliary: one Bool,
    overridesImplicitlyEnabled: one Bool
}
one sig ManifestJa, ManifestEn extends DeclaredManifestSubtype {}

fact ManifestDefinition {
    ManifestJa.isJapanese = True
    ManifestJa.isEnglish = False
    ManifestJa.xmlMode = XmlModeKeyboard
    ManifestJa.isAsciiCapable = False
    ManifestJa.isAuxiliary = False
    ManifestJa.overridesImplicitlyEnabled = False

    ManifestEn.isEnglish = True
    ManifestEn.isJapanese = False
    ManifestEn.xmlMode = XmlModeKeyboard
    ManifestEn.isAsciiCapable = True
    ManifestEn.isAuxiliary = False
    ManifestEn.overridesImplicitlyEnabled = False
}

// =========================================================================
// 1. DMN Table 1: ImeInitialModeResolutionPolicy
// =========================================================================

abstract sig InitRule {}
one sig InitR1, InitR2, InitR3, InitR4, InitR5, InitR6, InitDefault extends InitRule {}

sig InitialModeInput {
    isAsciiForcedField: one Bool,
    osSubtype: one SubtypeKind,
    bothSubtypesEnabledInOs: one Bool,
    osSubtypeChangedSinceLastStart: one Bool,
    hasSavedMode: one Bool,
    savedMode: one PrimaryMode,
    restarting: one Bool,
    currentMode: one KeyboardMode
}

fun evalInitRule[i: InitialModeInput]: one InitRule {
    (i.isAsciiForcedField = True) => InitR1 else
    (i.restarting = True and i.currentMode = ModeQwertySymbols and i.osSubtype != SubtypeJa) => InitR2 else
    (i.restarting = True and i.currentMode = ModeNumber and i.osSubtype != SubtypeEnQwerty) => InitR3 else
    (i.osSubtype = SubtypeEnQwerty and (i.bothSubtypesEnabledInOs = True or i.osSubtypeChangedSinceLastStart = True or i.hasSavedMode = False)) => InitR4 else
    (i.osSubtype = SubtypeJa and (i.bothSubtypesEnabledInOs = True or i.osSubtypeChangedSinceLastStart = True or i.hasSavedMode = False)) => InitR5 else
    (i.savedMode = PrimaryQwerty) => InitR6 else
    InitDefault
}

fun evalInitTargetMode[i: InitialModeInput]: one KeyboardMode {
    let r = evalInitRule[i] |
        (r = InitR1 or r = InitR4 or r = InitR6) => ModeQwerty else
        (r = InitR2) => ModeQwertySymbols else
        (r = InitR3) => ModeNumber else
        ModeKana
}

fun evalInitPersist[i: InitialModeInput]: one Bool {
    let r = evalInitRule[i] |
        (r = InitR4 or r = InitR5) => True else False
}

// =========================================================================
// 2. DMN Table 2: ImeOsSubtypeChangePolicy
// =========================================================================

abstract sig SubtypeChangeRule {}
one sig
    SubtypeChgR1,
    SubtypeChgR2,
    SubtypeChgR3,
    SubtypeChgR4,
    SubtypeChgR5,
    SubtypeChgR6Forced,
    SubtypeChgR6Normal,
    SubtypeChgR7,
    SubtypeChgDefault
extends SubtypeChangeRule {}

sig OsSubtypeChangeInput {
    newSubtype: one SubtypeKind,
    previousSubtype: one SubtypeKind,
    currentMode: one KeyboardMode,
    isAsciiForcedField: one Bool
}

fun evalSubtypeChangeRule[i: OsSubtypeChangeInput]: one SubtypeChangeRule {
    (i.newSubtype = SubtypeNone) => SubtypeChgR1 else
    (i.newSubtype = SubtypeEnQwerty and (i.currentMode = ModeQwerty or i.currentMode = ModeQwertySymbols)) => SubtypeChgR2 else
    (i.newSubtype = SubtypeJa and i.isAsciiForcedField = True) => SubtypeChgR3 else
    (i.newSubtype = SubtypeJa and i.currentMode = ModeKana) => SubtypeChgR4 else
    (i.newSubtype = SubtypeJa and i.currentMode = ModeNumber and i.previousSubtype = SubtypeJa) => SubtypeChgR5 else
    (i.newSubtype = SubtypeEnQwerty and i.isAsciiForcedField = True) => SubtypeChgR6Forced else
    (i.newSubtype = SubtypeEnQwerty) => SubtypeChgR6Normal else
    (i.newSubtype = SubtypeJa) => SubtypeChgR7 else
    SubtypeChgDefault
}

fun evalSubtypeChangeShouldSwitch[i: OsSubtypeChangeInput]: one Bool {
    let r = evalSubtypeChangeRule[i] |
        (r = SubtypeChgR6Forced or r = SubtypeChgR6Normal or r = SubtypeChgR7) => True else False
}

fun evalSubtypeChangeTargetMode[i: OsSubtypeChangeInput]: one KeyboardMode {
    let r = evalSubtypeChangeRule[i] |
        (r = SubtypeChgR7) => ModeKana else
        (r = SubtypeChgR6Forced or r = SubtypeChgR6Normal) => ModeQwerty else
        i.currentMode
}

fun evalSubtypeChangePersist[i: OsSubtypeChangeInput]: one Bool {
    let r = evalSubtypeChangeRule[i] |
        (r = SubtypeChgR6Normal or r = SubtypeChgR7) => True else False
}

// =========================================================================
// 3. DMN Table 3: ImeModeToOsSubtypeSyncPolicy
// =========================================================================

abstract sig ModeSyncRule {}
one sig
    SyncOsR1,
    SyncOsR2,
    SyncOsR3,
    SyncOsR4,
    SyncOsR5,
    SyncOsR6,
    SyncOsR7,
    SyncOsDefault
extends ModeSyncRule {}

sig ModeToOsSubtypeSyncInput {
    newMode: one KeyboardMode,
    currentOsSubtype: one SubtypeKind,
    isJapaneseSubtypeEnabled: one Bool,
    isEnglishSubtypeEnabled: one Bool
}

fun evalModeSyncRule[i: ModeToOsSubtypeSyncInput]: one ModeSyncRule {
    (i.newMode = ModeQwertySymbols or i.newMode = ModeNumber) => SyncOsR1 else
    (i.newMode = ModeQwerty and i.isEnglishSubtypeEnabled = False) => SyncOsR2 else
    (i.newMode = ModeKana and i.isJapaneseSubtypeEnabled = False) => SyncOsR3 else
    (i.newMode = ModeQwerty and i.currentOsSubtype = SubtypeEnQwerty) => SyncOsR4 else
    (i.newMode = ModeKana and i.currentOsSubtype = SubtypeJa) => SyncOsR5 else
    (i.newMode = ModeQwerty) => SyncOsR6 else
    (i.newMode = ModeKana) => SyncOsR7 else
    SyncOsDefault
}

fun evalModeSyncShouldSync[i: ModeToOsSubtypeSyncInput]: one Bool {
    let r = evalModeSyncRule[i] |
        (r = SyncOsR6 or r = SyncOsR7) => True else False
}

fun evalModeSyncTargetSubtype[i: ModeToOsSubtypeSyncInput]: one SubtypeKind {
    let r = evalModeSyncRule[i] |
        (r = SyncOsR6) => SubtypeEnQwerty else
        (r = SyncOsR7) => SubtypeJa else
        SubtypeNone
}

// =========================================================================
// 4. Safety Assertions
// =========================================================================

assert InitialModePolicyIsTotal {
    all i: InitialModeInput | one evalInitRule[i]
}
check InitialModePolicyIsTotal for 4

assert SubtypeChangePolicyIsTotal {
    all i: OsSubtypeChangeInput | one evalSubtypeChangeRule[i]
}
check SubtypeChangePolicyIsTotal for 4

assert ModeToSubtypeSyncPolicyIsTotal {
    all i: ModeToOsSubtypeSyncInput | one evalModeSyncRule[i]
}
check ModeToSubtypeSyncPolicyIsTotal for 4

assert AsciiForcedFieldAlwaysResolvesQwerty {
    all i: InitialModeInput |
        (i.isAsciiForcedField = True) implies
            (evalInitTargetMode[i] = ModeQwerty and evalInitPersist[i] = False)
    all c: OsSubtypeChangeInput |
        (c.isAsciiForcedField = True and c.newSubtype = SubtypeJa) implies
            evalSubtypeChangeShouldSwitch[c] = False
    all c: OsSubtypeChangeInput |
        (c.isAsciiForcedField = True and evalSubtypeChangeShouldSwitch[c] = True) implies
            (evalSubtypeChangeTargetMode[c] = ModeQwerty and evalSubtypeChangePersist[c] = False)
}
check AsciiForcedFieldAlwaysResolvesQwerty for 4

assert NoPingPongLoopOnOsSubtypeSync {
    all s: ModeToOsSubtypeSyncInput, c: OsSubtypeChangeInput |
        (evalModeSyncShouldSync[s] = True and
         c.newSubtype = evalModeSyncTargetSubtype[s] and
         c.currentMode = s.newMode) implies
            evalSubtypeChangeShouldSwitch[c] = False
}
check NoPingPongLoopOnOsSubtypeSync for 4

assert TemporaryOverlayNeverTriggersOsSync {
    all s: ModeToOsSubtypeSyncInput |
        (s.newMode = ModeQwertySymbols or s.newMode = ModeNumber) implies
            evalModeSyncShouldSync[s] = False
}
check TemporaryOverlayNeverTriggersOsSync for 4

assert DisabledTargetSubtypeNeverSynced {
    all s: ModeToOsSubtypeSyncInput |
        (s.newMode = ModeQwerty and s.isEnglishSubtypeEnabled = False) implies
            evalModeSyncShouldSync[s] = False
    all s: ModeToOsSubtypeSyncInput |
        (s.newMode = ModeKana and s.isJapaneseSubtypeEnabled = False) implies
            evalModeSyncShouldSync[s] = False
}
check DisabledTargetSubtypeNeverSynced for 4

assert SingleSubtypeRespectsSavedMode {
    all i: InitialModeInput |
        (i.isAsciiForcedField = False and
         i.restarting = False and
         i.bothSubtypesEnabledInOs = False and
         i.osSubtypeChangedSinceLastStart = False and
         i.hasSavedMode = True) implies
            ((i.savedMode = PrimaryQwerty implies evalInitTargetMode[i] = ModeQwerty) and
             (i.savedMode = PrimaryKana implies evalInitTargetMode[i] = ModeKana) and
             evalInitPersist[i] = False)
}
check SingleSubtypeRespectsSavedMode for 4

assert DualEnabledOsSubtypeAuthoritative {
    all i: InitialModeInput |
        (i.isAsciiForcedField = False and
         i.restarting = False and
         i.bothSubtypesEnabledInOs = True) implies
            ((i.osSubtype = SubtypeEnQwerty implies (evalInitTargetMode[i] = ModeQwerty and evalInitPersist[i] = True)) and
             (i.osSubtype = SubtypeJa implies (evalInitTargetMode[i] = ModeKana and evalInitPersist[i] = True)))
}
check DualEnabledOsSubtypeAuthoritative for 4

assert ManifestSatisfiesAndroidEnglishAsciiKeyboardContract {
    some s: DeclaredManifestSubtype |
        s.isEnglish = True and
        s.xmlMode = XmlModeKeyboard and
        s.isAsciiCapable = True and
        s.isAuxiliary = False and
        s.overridesImplicitlyEnabled = False
    some j: DeclaredManifestSubtype |
        j.isJapanese = True and
        j.xmlMode = XmlModeKeyboard and
        j.isAsciiCapable = False
    all d: DeclaredManifestSubtype |
        d.xmlMode = XmlModeKeyboard and
        d.isAuxiliary = False and
        d.overridesImplicitlyEnabled = False
}
check ManifestSatisfiesAndroidEnglishAsciiKeyboardContract for 4

// =========================================================================
// 5. Reachability Predicates (Non-Vacuity)
// =========================================================================

pred canSyncKanaToEnQwertySubtype {
    some s: ModeToOsSubtypeSyncInput |
        s.newMode = ModeQwerty and
        s.currentOsSubtype = SubtypeJa and
        s.isEnglishSubtypeEnabled = True and
        evalModeSyncShouldSync[s] = True and
        evalModeSyncTargetSubtype[s] = SubtypeEnQwerty
}
run canSyncKanaToEnQwertySubtype for 4

pred canApplyOsEnQwertyOnDualEnabledStart {
    some i: InitialModeInput |
        i.isAsciiForcedField = False and
        i.restarting = False and
        i.bothSubtypesEnabledInOs = True and
        i.osSubtype = SubtypeEnQwerty and
        evalInitTargetMode[i] = ModeQwerty and
        evalInitPersist[i] = True
}
run canApplyOsEnQwertyOnDualEnabledStart for 4

pred canPreserveSavedKanaOnSingleEnOs {
    some i: InitialModeInput |
        i.isAsciiForcedField = False and
        i.restarting = False and
        i.bothSubtypesEnabledInOs = False and
        i.osSubtypeChangedSinceLastStart = False and
        i.hasSavedMode = True and
        i.savedMode = PrimaryKana and
        i.osSubtype = SubtypeEnQwerty and
        evalInitTargetMode[i] = ModeKana and
        evalInitPersist[i] = False
}
run canPreserveSavedKanaOnSingleEnOs for 4

pred canForceQwertyWithoutPersistingOnPasswordField {
    some i: InitialModeInput |
        i.isAsciiForcedField = True and
        i.osSubtype = SubtypeJa and
        i.savedMode = PrimaryKana and
        evalInitTargetMode[i] = ModeQwerty and
        evalInitPersist[i] = False
}
run canForceQwertyWithoutPersistingOnPasswordField for 4
