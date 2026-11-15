"""cadwell_args の単体テスト (CADWe'll / win32 不要)。python -I -m pytest tools/test_cadwell_args.py"""
import os, sys, tempfile, unittest
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cadwell_args import parse_pairs, parse_hidden_args, check_pairs, timeout_seconds


class ParseTest(unittest.TestCase):
    def test_single_pair(self):
        self.assertEqual(parse_pairs(['a.tfv', 'a.pdf']), [('a.tfv', 'a.pdf')])

    def test_multi_pair(self):
        self.assertEqual(parse_pairs(['a.tfv', 'a.pdf', 'b.tfv', 'b.pdf']),
                         [('a.tfv', 'a.pdf'), ('b.tfv', 'b.pdf')])

    def test_odd_and_empty(self):
        for args in ([], ['a.tfv'], ['a.tfv', 'a.pdf', 'b.tfv']):
            with self.assertRaises(ValueError):
                parse_pairs(args)

    def test_hidden_old_form_no_log(self):
        self.assertEqual(parse_hidden_args(['a.tfv', 'a.pdf']), ([('a.tfv', 'a.pdf')], None))

    def test_hidden_old_form_with_log(self):
        self.assertEqual(parse_hidden_args(['a.tfv', 'a.pdf', 'x.log']), ([('a.tfv', 'a.pdf')], 'x.log'))

    def test_hidden_multi_no_log(self):
        self.assertEqual(parse_hidden_args(['a.tfv', 'a.pdf', 'b.tfv', 'b.pdf']),
                         ([('a.tfv', 'a.pdf'), ('b.tfv', 'b.pdf')], None))

    def test_hidden_log_flag_positions(self):
        want = ([('a.tfv', 'a.pdf'), ('b.tfv', 'b.pdf')], 'x.log')
        self.assertEqual(parse_hidden_args(['--log', 'x.log', 'a.tfv', 'a.pdf', 'b.tfv', 'b.pdf']), want)
        self.assertEqual(parse_hidden_args(['a.tfv', 'a.pdf', 'b.tfv', 'b.pdf', '--log', 'x.log']), want)
        self.assertEqual(parse_hidden_args(['--log', 'x.log', 'a.tfv', 'a.pdf']), ([('a.tfv', 'a.pdf')], 'x.log'))

    def test_hidden_bad(self):
        for args in (['a.tfv', 'a.pdf', 'b.tfv', 'b.pdf', 'c.tfv'], ['a.tfv'], [],
                     ['a.tfv', 'a.pdf', '--log'], ['--log', 'x', '--log', 'y', 'a.tfv', 'a.pdf'],
                     ['--log', 'x.log', 'a.tfv', 'a.pdf', 'b.tfv']):
            with self.assertRaises(ValueError, msg=args):
                parse_hidden_args(args)

    def test_timeout_grows(self):
        self.assertEqual(timeout_seconds(1), 400)  # 従来値
        self.assertGreater(timeout_seconds(5), timeout_seconds(2))


class CheckTest(unittest.TestCase):
    def setUp(self):
        self.d = tempfile.TemporaryDirectory()
        self.tfv = os.path.join(self.d.name, 'a.tfv')
        open(self.tfv, 'w').close()

    def tearDown(self):
        self.d.cleanup()

    def p(self, name):
        return os.path.join(self.d.name, name)

    def test_ok(self):
        self.assertEqual(check_pairs([(self.tfv, self.p('a.pdf')), (self.tfv, self.p('b.pdf'))]), [])

    def test_missing_tfv(self):
        errs = check_pairs([(self.tfv, self.p('a.pdf')), (self.p('nope.tfv'), self.p('b.pdf'))])
        self.assertEqual(len(errs), 1)
        self.assertIn('input tfv not found', errs[0])

    def test_existing_output(self):
        open(self.p('a.pdf'), 'w').close()
        errs = check_pairs([(self.tfv, self.p('a.pdf'))])
        self.assertEqual(len(errs), 1)
        self.assertIn('refusing to overwrite', errs[0])

    def test_missing_out_dir(self):
        errs = check_pairs([(self.tfv, self.p(os.path.join('nodir', 'a.pdf')))])
        self.assertTrue(any('output directory not found' in e for e in errs))

    def test_duplicate_output(self):
        errs = check_pairs([(self.tfv, self.p('a.pdf')), (self.tfv, self.p('a.pdf'))])
        self.assertTrue(any('output given twice' in e for e in errs))


if __name__ == '__main__':
    unittest.main()
