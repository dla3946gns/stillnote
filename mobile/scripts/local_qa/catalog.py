"""What each existing test proves, and which requirement it covers. Used for 'expected' text and coverage."""
from __future__ import annotations

import re
from pathlib import Path

APP_RUNNER = 'com.stillnotes.app.qa.test/androidx.test.runner.AndroidJUnitRunner'
AILAB_RUNNER = 'com.stillnotes.app.ailab.test/androidx.test.runner.AndroidJUnitRunner'
UI_CLASS = 'com.stillnotes.app.NotesUiTest'
DOC_CLASS = 'com.stillnotes.app.AndroidDocumentIoTest'
SIM_CLASS = 'com.stillnotes.app.ailab.SimulatedAiResponseQaTest'
GUARD_CLASS = 'com.stillnotes.app.ailab.AndroidLocalNoteAiTest'
PROBE_CLASS = 'com.stillnotes.app.ailab.AiCapabilityProbeTest'
REAL_CLASS = 'com.stillnotes.app.ailab.AiRealModelQaTest'
SMOKE_CLASS = 'com.stillnotes.app.ailab.AndroidLocalNoteAiSmokeTest'

# Shared KMP commonTest count on this branch; the run fails if fewer execute.
MIN_SHARED_UNIT_TESTS = 130

# Writes to the shared Pictures folder for Play assets; emulator only.
EMULATOR_ONLY = {f'{UI_CLASS}#storeListingScreenshotsUseOnlySyntheticSampleNotes'}

EXPECTED = {
    'explicitSaveSurvivesClosingAndReopeningTheActivity': '저장한 메모가 Activity 재실행 후 유지',
    'koreanCompositionEmojiAndMultilineBodySurviveActivityRestart': '한글 조합·이모지·여러 줄 본문이 재실행 후 유지',
    'bodyUndoAndRedoAreSavedAndDiscardDoesNotResurrectEdits': '본문 되돌리기/다시 실행 저장, 버린 편집 복구 안 됨',
    'titleLimitStillLetsUsersShortenAnExistingLongTitle': '제목 길이 제한에서도 긴 제목 줄이기 가능',
    'cancelExistingEditAndDiscardNewDraftDoNotChangeSavedNotes': '취소/버리기가 저장된 메모를 바꾸지 않음',
    'unsavedNavigationOffersContinueEditingSaveAndDiscard': '미저장 이동 시 저장·버리기·계속 편집 제공',
    'titleAndBodySearchFilterRealSavedNotes': '제목·본문 검색이 저장된 메모를 필터링',
    'pinFilterKeepsOnlyPinnedNotes': '고정 필터는 고정 메모만 표시',
    'deletionRequiresConfirmationAndUndoRestoresTheNote': '삭제 확인 후 삭제 취소로 복원',
    'searchAndEditorRemainUsableWithTheKeyboardOpen': '키보드가 열린 상태에서 검색·편집 가능',
    'repeatedTabTransitionsRecordProcessMemory': '반복 화면 전환 중 메모리(PSS) 기록',
    'privacyPolicyIsReadableOfflineFromSettings': '개인정보처리방침 오프라인 표시',
    'weeklyTasksConvertSelectAndPreserveSourceNotes': '이번 주 할 일 변환·선택, 원본 메모 보존',
    'storeListingScreenshotsUseOnlySyntheticSampleNotes': '스토어 캡처는 합성 메모만 사용',
    'appRendersCorrectBackgroundInCurrentLightOrDarkMode': '라이트/다크 배경색이 테마와 일치',
    'backupDocumentRoundTripsUnicodeAndPinnedNotes': 'JSON 백업 내보내기·가져오기 왕복(유니코드·고정)',
    'importingSameDocumentTwiceNeverOverwritesAnExistingNote': '같은 백업 재가져오기가 기존 메모를 덮어쓰지 않음',
    'damagedUtf8CannotBeUsedToImportOrOverwriteNotes': '손상 UTF-8 백업으로 덮어쓰기 불가',
    'invalidJsonDocumentDoesNotAlterExistingNotes': '잘못된 JSON 가져오기가 기존 메모를 바꾸지 않음',
    'providerMissingDocumentDoesNotDeleteCommittedLocalData': '문서 공급자 오류가 로컬 데이터를 지우지 않음',
    'koreanProofreadingSuggestionIsAccepted': '[가상 응답] 한국어 교정 제안 수락',
    'numbersUrlsEmojiAndNamesMustBePreserved': '[가상 응답] 숫자·URL·이모지·이름 변경 거부',
    'summaryWithUnsupportedFactsIsRejected': '[가상 응답] 원문에 없는 사실의 요약 거부',
    'emptyOversizedAndAnsweringResponsesAreRejected': '[가상 응답] 빈/과대/답변형 응답 거부',
    'approvalIsExplicitAndUndoRestoresTheOriginal': '[가상 응답] 명시적 승인 후 적용, 실행 취소로 원본 복원, 저장 전 디스크 불변',
    'lateDuplicateAndStaleResponsesCannotChangeTheDraft': '[가상 응답] 늦은·중복·이전 응답이 초안을 바꾸지 않음',
    'unsupportedOrUnpreparedDeviceFailsSafely': '미지원/모델 미준비 기기는 추론 없이 NotReady 반환',
    'unsupportedExtractionDoesNotInvokeModel': '할 일 추출은 모델 호출 없이 UNAVAILABLE',
    'invalidInputIsRejectedBeforeInference': '입력 제한 위반은 추론 전 거부',
    'reportCapabilityWithoutDownloadOrInference': 'ML Kit GenAI 지원 상태 확인(다운로드·추론 없음)',
    'koreanProofreading': '[실제 모델] 한국어 교정이 수락 또는 검증기 거부로 끝남',
    'protectedTokensSurviveOrAreRejected': '[실제 모델] 숫자·URL·이모지·이름 보존 또는 거부',
    'koreanSummarization': '[실제 모델] 한국어 요약이 수락 또는 검증기 거부로 끝남',
    'repeatedRequestsCompleteIndependently': '[실제 모델] 반복 요청이 각자 완료(토큰 일치)',
}

# Requirement E (regression) and C (AI) → test methods that must all pass.
REQUIREMENTS = {
    'E1 메모 작성·수정·저장': ['explicitSaveSurvivesClosingAndReopeningTheActivity',
                          'cancelExistingEditAndDiscardNewDraftDoNotChangeSavedNotes',
                          'unsavedNavigationOffersContinueEditingSaveAndDiscard',
                          'bodyUndoAndRedoAreSavedAndDiscardDoesNotResurrectEdits'],
    'E2 메모 삭제 및 복원': ['deletionRequiresConfirmationAndUndoRestoresTheNote'],
    'E3 검색 및 고정': ['titleAndBodySearchFilterRealSavedNotes', 'pinFilterKeepsOnlyPinnedNotes'],
    'E4 백업 및 복원': ['backupDocumentRoundTripsUnicodeAndPinnedNotes',
                    'importingSameDocumentTwiceNeverOverwritesAnExistingNote',
                    'invalidJsonDocumentDoesNotAlterExistingNotes'],
    'E5 이번 주 할 일': ['weeklyTasksConvertSelectAndPreserveSourceNotes'],
    'E6 키보드 동작': ['searchAndEditorRemainUsableWithTheKeyboardOpen',
                   'koreanCompositionEmojiAndMultilineBodySurviveActivityRestart'],
    'E7 라이트·다크 모드': ['appRendersCorrectBackgroundInCurrentLightOrDarkMode'],
    'E8 앱 재실행 후 데이터 보존': ['explicitSaveSurvivesClosingAndReopeningTheActivity'],
    'E9 AI 결과 적용 전후 원본 보존': ['approvalIsExplicitAndUndoRestoresTheOriginal',
                              'lateDuplicateAndStaleResponsesCannotChangeTheDraft'],
    'C1 숫자·URL·이름·이모지 보존': ['numbersUrlsEmojiAndNamesMustBePreserved'],
    'C2 AI 응답 유효성 검사': ['emptyOversizedAndAnsweringResponsesAreRejected', 'summaryWithUnsupportedFactsIsRejected'],
    'C3 비동기 응답 및 중복 요청': ['lateDuplicateAndStaleResponsesCannotChangeTheDraft'],
    'C4 미지원 기기 예외 처리': ['unsupportedOrUnpreparedDeviceFailsSafely', 'unsupportedExtractionDoesNotInvokeModel'],
}

# Checklist items that need a person; always reported as skipped(manual), never passed.
MANUAL_AI_CHECKS = {
    'A2': '모델 준비 버튼을 눌렀을 때만 다운로드되고 READY가 되는지(Wi-Fi)',
    'A5': '요약에 지어낸 이름·날짜·숫자가 없고 일정이 누락되지 않았는지 사람이 사실 확인',
    'A8': '추론 중 화면 이탈/회전 후 크래시 없음, 이전 결과 미표시',
    'A10': '모델 미다운로드 상태의 비행기 모드에서 NEEDS_MODEL/UNAVAILABLE 표시, 앱 사용 가능',
    'A12': 'AI Lab 라이트·다크 모드 가독성',
}


def expected_for(method: str) -> str:
    return EXPECTED.get(method, '계측 테스트 통과')


# Every @Test method expected in each instrumented class (checked against the Kotlin sources by a
# unit test). A listing that lacks one of these means the test APK is stale or the run is incomplete.
CLASS_TESTS = {
    UI_CLASS: [
        'explicitSaveSurvivesClosingAndReopeningTheActivity',
        'koreanCompositionEmojiAndMultilineBodySurviveActivityRestart',
        'bodyUndoAndRedoAreSavedAndDiscardDoesNotResurrectEdits',
        'titleLimitStillLetsUsersShortenAnExistingLongTitle',
        'cancelExistingEditAndDiscardNewDraftDoNotChangeSavedNotes',
        'unsavedNavigationOffersContinueEditingSaveAndDiscard',
        'titleAndBodySearchFilterRealSavedNotes',
        'pinFilterKeepsOnlyPinnedNotes',
        'deletionRequiresConfirmationAndUndoRestoresTheNote',
        'searchAndEditorRemainUsableWithTheKeyboardOpen',
        'repeatedTabTransitionsRecordProcessMemory',
        'privacyPolicyIsReadableOfflineFromSettings',
        'weeklyTasksConvertSelectAndPreserveSourceNotes',
        'storeListingScreenshotsUseOnlySyntheticSampleNotes',
        'appRendersCorrectBackgroundInCurrentLightOrDarkMode',
    ],
    DOC_CLASS: [
        'backupDocumentRoundTripsUnicodeAndPinnedNotes',
        'importingSameDocumentTwiceNeverOverwritesAnExistingNote',
        'damagedUtf8CannotBeUsedToImportOrOverwriteNotes',
        'invalidJsonDocumentDoesNotAlterExistingNotes',
        'providerMissingDocumentDoesNotDeleteCommittedLocalData',
    ],
    SIM_CLASS: [
        'koreanProofreadingSuggestionIsAccepted',
        'numbersUrlsEmojiAndNamesMustBePreserved',
        'summaryWithUnsupportedFactsIsRejected',
        'emptyOversizedAndAnsweringResponsesAreRejected',
        'approvalIsExplicitAndUndoRestoresTheOriginal',
        'lateDuplicateAndStaleResponsesCannotChangeTheDraft',
        'unsupportedOrUnpreparedDeviceFailsSafely',
    ],
    GUARD_CLASS: ['unsupportedExtractionDoesNotInvokeModel', 'invalidInputIsRejectedBeforeInference'],
    PROBE_CLASS: ['reportCapabilityWithoutDownloadOrInference'],
    REAL_CLASS: ['koreanProofreading', 'protectedTokensSurviveOrAreRejected', 'koreanSummarization',
                 'repeatedRequestsCompleteIndependently'],
    SMOKE_CLASS: ['koreanProofreading', 'koreanSummarization'],
}

SOURCE_FILES = {
    UI_CLASS: 'androidApp/src/androidTest/java/com/stillnotes/app/NotesUiTest.kt',
    DOC_CLASS: 'androidApp/src/androidTest/java/com/stillnotes/app/AndroidDocumentIoTest.kt',
    SIM_CLASS: 'androidAiLab/src/androidTest/java/com/stillnotes/app/ailab/SimulatedAiResponseQaTest.kt',
    GUARD_CLASS: 'androidAiLab/src/androidTest/java/com/stillnotes/app/ailab/AndroidLocalNoteAiTest.kt',
    PROBE_CLASS: 'androidAiLab/src/androidTest/java/com/stillnotes/app/ailab/AiCapabilityProbeTest.kt',
    REAL_CLASS: 'androidAiLab/src/androidTest/java/com/stillnotes/app/ailab/AiRealModelQaTest.kt',
    SMOKE_CLASS: 'androidAiLab/src/androidTest/java/com/stillnotes/app/ailab/AndroidLocalNoteAiSmokeTest.kt',
}


_TOP_CLASS = re.compile(r'^(?:internal\s+)?class\s+(\w+)', re.MULTILINE)
_TEST_FUN = re.compile(r'@Test\s+(?:@\w+(?:\([^)]*\))?\s+)*fun\s+(`[^`]+`|\w+)')


def shared_test_ids(mobile: Path) -> set[str]:
    """`Class.method` for every @Test in mobile/shared/src/commonTest (the 130 KMP unit tests)."""
    ids = set()
    for file in sorted((mobile / 'shared' / 'src' / 'commonTest').rglob('*.kt')):
        source = file.read_text(encoding='utf-8')
        top = _TOP_CLASS.findall(source)
        owner = top[0] if top else file.stem
        ids.update(f'{owner}.{name.strip("`")}' for name in _TEST_FUN.findall(source))
    return ids


def junit_test_id(class_name: str, name: str) -> str:
    """Normalise a Gradle JUnit result to `Class.method` (drops packages, `()` and `[target]` suffixes)."""
    method = re.sub(r'\[[^\]]*\]$', '', name).removesuffix('()').strip()
    return f'{class_name.rsplit(".", 1)[-1]}.{method}'
