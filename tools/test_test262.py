"""Exercise the regression check with small, deliberately inconsistent inventories."""
from pathlib import Path
import tempfile
import unittest

from test262 import PASS, baseline, changes, compare, read, require_pass, write_baseline


class RegressionChecks(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.raw = {('a.js', 'default'): PASS, ('a.js', 'strict'): 'fail',
                    ('b.js', 'default'): 'fail', ('c.js', 'module'): PASS}
        self.profile = {('a.js', 'strict'): 'fail\tharness-pass\thelper'}
        self.negatives = {('c.js', 'module'): 'parse\tSyntaxError\tEARLY\tSyntaxError: test'}
        write_baseline(self.root, 'pin', self.raw, self.profile, self.negatives)
        self.floor = baseline(self.root)

    def check(self, revision='pin'):
        report = compare(revision, self.raw, self.profile, self.negatives, *self.floor)
        require_pass(report)
        return report

    def test_gain_does_not_mask_loss_at_the_same_total(self):
        self.raw['b.js', 'default'] = PASS
        self.assertEqual(self.check()['gained'], [('b.js', 'default')])
        self.raw['a.js', 'default'] = 'fail'
        with self.assertRaisesRegex(ValueError, 'a.js default'):
            self.check()

    def test_old_failure_cannot_hide_an_incomplete_run(self):
        for status in ('limit', 'unsupported-harness', 'async-incomplete', 'unverified-negative'):
            self.raw['b.js', 'default'] = status
            with self.subTest(status=status), self.assertRaisesRegex(ValueError, 'incomplete'):
                self.check()

    def test_improved_negative_is_protected_after_reference_update(self):
        self.raw['b.js', 'default'] = PASS
        self.negatives['b.js', 'default'] = 'runtime\tTypeError\tGUEST_ERROR\tTypeError: test'
        self.assertEqual(self.check()['gained'], [('b.js', 'default')])
        write_baseline(self.root, 'pin', self.raw, self.profile, self.negatives)
        self.floor = baseline(self.root)
        self.assertEqual(self.check()['gained'], [])
        del self.negatives['b.js', 'default']
        with self.assertRaisesRegex(ValueError, 'negatives'):
            self.check()

    def test_missing_variant_of_existing_file_or_changed_pin(self):
        with self.assertRaisesRegex(ValueError, 'test262'):
            self.check('later')
        del self.raw['a.js', 'default']
        with self.assertRaisesRegex(ValueError, 'inventory'):
            self.check()
        self.raw['a.js', 'raw'] = PASS
        with self.assertRaisesRegex(ValueError, 'inventory'):
            self.check()

    def test_profile_loss_exclusion_or_inconsistent_original(self):
        for decision in ('fail\tfail\thelper', 'fail\texcluded\tnew', 'bad\tharness-pass\thelper'):
            with self.subTest(decision=decision), self.assertRaises(ValueError):
                self.profile['a.js', 'strict'] = decision
                self.check()
        self.profile.clear()
        with self.assertRaisesRegex(ValueError, 'incompatible'):
            self.check()

    def test_negative_evidence_is_tied_to_the_case_phase_and_type(self):
        for evidence in ('runtime\tSyntaxError\tEARLY\tSyntaxError: test',
                         'parse\tSyntaxError\tLINKAGE\tSyntaxError: test',
                         'parse\tTypeError\tEARLY\tTypeError: test',
                         'parse\tSyntaxError\tEARLY\tError: test'):
            with self.subTest(evidence=evidence), self.assertRaises(ValueError):
                self.negatives['c.js', 'module'] = evidence
                self.check()
        self.negatives.clear()
        with self.assertRaisesRegex(ValueError, 'negatives'):
            self.check()

    def test_duplicate_and_runner_errors(self):
        file = self.root / 'suite.tsv'
        for rows in ('x\traw\tfail\nx\traw\tharness-pass\n', 'x\traw\trunner-Exception\n'):
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                file.write_text(rows)
                read(file)
        file = self.root / 'unresolved.tsv'
        file.write_text(file.read_text() * 2)
        with self.assertRaisesRegex(ValueError, 'unique'):
            baseline(self.root)

    def test_other_inventory_reports_additions_removals_and_source_changes_separately(self):
        after = {('a.js', 'default'): PASS, ('a.js', 'strict'): 'fail',
                 ('b.js', 'default'): PASS, ('d.js', 'module'): PASS}
        delta = list(changes(self.raw, after, {'a.js': 'old', 'b.js': 'same'},
                             {'a.js': 'new', 'b.js': 'same'}))
        self.assertEqual([row[0] for row in delta],
                         ['modified', 'modified', 'result', 'removed', 'added'])
        self.assertEqual(self.check()['gained'], [])


if __name__ == '__main__':
    unittest.main()
