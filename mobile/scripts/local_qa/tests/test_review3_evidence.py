"""Real model evidence completeness regression checks."""
import unittest

from local_qa import suites
from local_qa.results import Mode, TestCase


class EvidenceCompletenessTests(unittest.TestCase):
    def event(self, name, token, **extra):
        return {'kind': 'real', 'case': name, 'op': 'PROOFREAD', 'request_id': token,
                'inference': 'COMPLETED', 'outcome': 'SUCCESS', 'validation': 'ACCEPTED',
                'quality': 'UNVERIFIED', 'offline': 'false', 'ms': '1',
                'pss_kib_before': '2', 'pss_kib_after': '3', **extra}

    def case(self):
        return TestCase('AI-REAL-repeat', 'repeatedRequestsCompleteIndependently', 'ai-real', Mode.AI_REAL, 'e')

    def test_both_requests_required(self):
        first = self.event('proofread-repeat-1', '101')
        second = self.event('proofread-repeat-2', '102')
        self.assertFalse(suites.complete_real_evidence(self.case(), [first]))
        self.assertTrue(suites.complete_real_evidence(self.case(), [first, second]))

    def test_duplicate_token_and_missing_inference_fail(self):
        first = self.event('proofread-repeat-1', '101')
        second = self.event('proofread-repeat-2', '101')
        self.assertFalse(suites.complete_real_evidence(self.case(), [first, second]))
        second = self.event('proofread-repeat-2', '102', inference='NOT_RUN')
        self.assertFalse(suites.complete_real_evidence(self.case(), [first, second]))

    def test_smoke_must_show_success(self):
        case = TestCase('AI-REAL-SMOKE-proofread', 'koreanProofreading', 'ai-real', Mode.AI_REAL, 'e')
        event = self.event('smoke-proofread', '41')
        self.assertTrue(suites.complete_real_evidence(case, [event]))
        event['outcome'] = event['validation'] = 'REJECTED_EMPTY'
        self.assertFalse(suites.complete_real_evidence(case, [event]))
