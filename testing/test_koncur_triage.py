#!/usr/bin/env python3
"""Unit tests for koncur_triage. Run: python3 -I -m unittest -v (from testing/)."""
import unittest
import koncur_triage as kt

CFG = dict(kt.DEFAULT_CFG)


def ruleset(name, violations=None, tags=None, unmatched=None):
    rs = {"name": name}
    if violations:
        rs["violations"] = violations
    if tags:
        rs["tags"] = tags
    if unmatched:
        rs["unmatched"] = unmatched
    return rs


def incident(uri, line):
    return {"uri": uri, "lineNumber": line, "message": "ignored text"}


class DiffTests(unittest.TestCase):
    def test_identical_outputs_no_divergence(self):
        doc = [ruleset("rs", {"r1": {"incidents": [incident("file:///source/A.java", 10)]}})]
        self.assertEqual(kt.diff_test("t", doc, doc, CFG), [])

    def test_java_fewer_and_more(self):
        golden = [ruleset("rs", {"r1": {"incidents": [incident("file:///source/A.java", 10)]}})]
        actual = [ruleset("rs", {"r1": {"incidents": [incident("file:///source/B.java", 20)]}})]
        kinds = sorted(d.kind for d in kt.diff_test("t", golden, actual, CFG))
        self.assertEqual(kinds, ["java-fewer", "java-more"])

    def test_message_drift_is_not_a_divergence(self):
        # same uri+line, different message -> ignored
        golden = [ruleset("rs", {"r1": {"incidents": [
            {"uri": "file:///source/A.java", "lineNumber": 5, "message": "old"}]}})]
        actual = [ruleset("rs", {"r1": {"incidents": [
            {"uri": "file:///source/A.java", "lineNumber": 5, "message": "NEW TEXT"}]}})]
        self.assertEqual(kt.diff_test("t", golden, actual, CFG), [])

    def test_dependency_line_shift_ignored(self):
        # dependency uri, different line, same count per file -> no divergence (count-based)
        golden = [ruleset("rs", {"r1": {"incidents": [incident("file:///cache/m2/x/Foo.java", 40)]}})]
        actual = [ruleset("rs", {"r1": {"incidents": [incident("file:///m2/x/Foo.java", 41)]}})]
        self.assertEqual(kt.diff_test("t", golden, actual, CFG), [])

    def test_uri_base_dir_independent(self):
        # Hub prefixes the repo subdir (…/book-server/src/main/java/X); CLI/golden does not. Same finding.
        golden = [ruleset("rs", {"r1": {"incidents": [
            incident("file:///source/src/main/java/com/x/A.java", 14)]}})]
        actual = [ruleset("rs", {"r1": {"incidents": [
            incident("file:///source/book-server/src/main/java/com/x/A.java", 14)]}})]
        self.assertEqual(kt.diff_test("t", golden, actual, CFG), [])

    def test_uri_basename_fallback_for_non_src_paths(self):
        # files not under a src root (e.g. python) fall back to basename, so differing dirs still match
        golden = [ruleset("rs", {"r1": {"incidents": [incident("file:///source/file_a.py", 3)]}})]
        actual = [ruleset("rs", {"r1": {"incidents": [
            incident("file:///source/examples/python/file_a.py", 3)]}})]
        self.assertEqual(kt.diff_test("t", golden, actual, CFG), [])

    def test_decompiled_binary_line_shift_ignored(self):
        # java-project/ decompiled output: decompiler line numbers differ; same count -> no divergence
        golden = [ruleset("rs", {"r1": {"incidents": [
            incident("file:///source/java-project/src/main/java/A.java", 7),
            incident("file:///source/java-project/src/main/java/A.java", 8)]}})]
        actual = [ruleset("rs", {"r1": {"incidents": [
            incident("file:///source/java-project/src/main/java/A.java", 12),
            incident("file:///source/java-project/src/main/java/A.java", 13)]}})]
        self.assertEqual(kt.diff_test("t", golden, actual, CFG), [])

    def test_nonsource_count_mismatch_is_divergence(self):
        # decompiled: golden has 2 incidents in the file, actual 1 -> one java-fewer
        golden = [ruleset("rs", {"r1": {"incidents": [
            incident("file:///source/java-project/src/main/java/A.java", 7),
            incident("file:///source/java-project/src/main/java/A.java", 8)]}})]
        actual = [ruleset("rs", {"r1": {"incidents": [
            incident("file:///source/java-project/src/main/java/A.java", 7)]}})]
        kinds = [d.kind for d in kt.diff_test("t", golden, actual, CFG)]
        self.assertEqual(kinds, ["java-fewer"])

    def test_application_source_no_tolerance(self):
        golden = [ruleset("rs", {"r1": {"incidents": [incident("file:///source/A.java", 10)]}})]
        actual = [ruleset("rs", {"r1": {"incidents": [incident("file:///source/A.java", 11)]}})]
        self.assertEqual(len(kt.diff_test("t", golden, actual, CFG)), 2)  # fewer + more

    def test_unmatched_lists_are_not_diffed(self):
        # `unmatched` is the inverse of incidents -> intentionally ignored (no noise divergences)
        golden = [ruleset("rs", unmatched=["only-in-golden"])]
        actual = [ruleset("rs", unmatched=["new-rule-00010"])]
        self.assertEqual(kt.diff_test("t", golden, actual, CFG), [])

    def test_tag_added_and_dropped_directions(self):
        cfg = dict(kt.DEFAULT_CFG); cfg["diff_tags"] = True
        golden = [ruleset("rs", tags=["Kept", "Dropped"])]
        actual = [ruleset("rs", tags=["Kept", "Added"])]
        kinds = {(d.kind, d.detail) for d in kt.diff_test("t", golden, actual, cfg)}
        self.assertEqual(kinds, {("tag-dropped", "Dropped"), ("tag-added", "Added")})

    def test_tags_not_diffed_when_disabled(self):
        # diff_tags=false (ledger policy): tags are engine/ruleset-derived, not provider incidents
        cfg = dict(kt.DEFAULT_CFG); cfg["diff_tags"] = False
        golden = [ruleset("rs", tags=["Dropped"])]
        actual = [ruleset("rs", tags=["Added"])]
        self.assertEqual(kt.diff_test("t", golden, actual, cfg), [])


class ClassifyGateTests(unittest.TestCase):
    def _div(self, test="daytrader", ruleset="ee-to-quarkus", rule="r1", kind="java-fewer"):
        return kt.Divergence(test, ruleset, rule, kind, ("u", 1, False))

    def test_go_wrong_accepted_is_explained(self):
        ledger = [{"test": "daytrader", "rule": "ee-to-quarkus-00020",
                   "classification": "go-wrong", "status": "accepted"}]
        d = self._div(rule="ee-to-quarkus-00020")
        self.assertEqual(kt.classify(d, ledger), kt.EXPLAINED)

    def test_benign_wildcard_rule_match(self):
        ledger = [{"tests": ["daytrader"], "rule": "hibernate-orm7-to-quarkus-*",
                   "classification": "benign", "status": "accepted"}]
        d = self._div(rule="hibernate-orm7-to-quarkus-00050")
        self.assertEqual(kt.classify(d, ledger), kt.EXPLAINED)

    def test_java_wrong_is_known_bug(self):
        ledger = [{"test": "tomcat-legacy", "classification": "java-wrong", "status": "open"}]
        d = self._div(test="tomcat-legacy", rule="anything")
        self.assertEqual(kt.classify(d, ledger), kt.KNOWN_BUG)

    def test_needs_triage_is_pending(self):
        ledger = [{"tests": ["daytrader"], "rule": "r1",
                   "classification": "benign", "status": "needs-triage"}]
        self.assertEqual(kt.classify(self._div(), ledger), kt.PENDING)

    def test_no_entry_is_unexplained(self):
        self.assertEqual(kt.classify(self._div(), []), kt.UNEXPLAINED)

    def test_direction_scoped_entry_accepts_one_direction_only(self):
        # accept "java finds more" test-wide, but still flag "java finds fewer" (a regression)
        ledger = [{"test": "seam-booking", "direction": "java-more",
                   "classification": "go-wrong", "status": "accepted"}]
        more = kt.Divergence("seam-booking", "rs", "r1", "java-more", ("u", 1, False))
        fewer = kt.Divergence("seam-booking", "rs", "r1", "java-fewer", ("u", 1, False))
        self.assertEqual(kt.classify(more, ledger), kt.EXPLAINED)
        self.assertEqual(kt.classify(fewer, ledger), kt.UNEXPLAINED)

    def test_wrong_test_does_not_match(self):
        ledger = [{"test": "seam-booking", "classification": "go-wrong", "status": "accepted"}]
        self.assertEqual(kt.classify(self._div(test="daytrader"), ledger), kt.UNEXPLAINED)

    def test_gate_passes_when_all_explained(self):
        ledger = [{"test": "daytrader", "classification": "go-wrong", "status": "accepted"}]
        code, buckets = kt.gate([self._div()], ledger)
        self.assertEqual(code, 0)
        self.assertEqual(len(buckets[kt.EXPLAINED]), 1)

    def test_gate_fails_on_unexplained(self):
        code, _ = kt.gate([self._div()], [])
        self.assertEqual(code, 1)

    def test_gate_known_bug_fails_by_default_but_allowed_with_flag(self):
        ledger = [{"test": "daytrader", "classification": "java-wrong", "status": "open"}]
        self.assertEqual(kt.gate([self._div()], ledger)[0], 1)
        self.assertEqual(kt.gate([self._div()], ledger, allow_known=True)[0], 0)


class JavaRuleScopingTests(unittest.TestCase):
    def test_when_uses_java_detects_capabilities(self):
        self.assertTrue(kt._when_uses_java({"java.referenced": {"location": "ANNOTATION"}}))
        self.assertTrue(kt._when_uses_java({"java.dependency": {"name": "x"}}))

    def test_when_uses_java_recurses_and_or_not(self):
        self.assertTrue(kt._when_uses_java({"or": [{"builtin.file": {}}, {"java.referenced": {}}]}))
        self.assertTrue(kt._when_uses_java({"and": [{"not": {"java.dependency": {}}}]}))

    def test_when_uses_java_false_for_builtin_only(self):
        self.assertFalse(kt._when_uses_java({"builtin.file": {"pattern": r"^.*\.properties$"}}))
        self.assertFalse(kt._when_uses_java({"or": [{"builtin.xml": {}}, {"builtin.filecontent": {}}]}))
        self.assertFalse(kt._when_uses_java(None))

    def _rulesets_dir(self):
        import tempfile, os, yaml
        d = tempfile.mkdtemp()
        os.makedirs(os.path.join(d, "sub"))
        with open(os.path.join(d, "a.yaml"), "w") as f:
            yaml.safe_dump([
                {"ruleID": "java-ref", "when": {"java.referenced": {"location": "TYPE"}}},
                {"ruleID": "builtin-only", "when": {"builtin.file": {"pattern": "x"}}},
            ], f)
        with open(os.path.join(d, "sub", "b.windup.yaml"), "w") as f:
            yaml.safe_dump([
                {"ruleID": "java-dep", "when": {"or": [{"builtin.xml": {}}, {"java.dependency": {"name": "y"}}]}},
            ], f)
        with open(os.path.join(d, "ruleset.yaml"), "w") as f:  # metadata: contributes nothing
            f.write("name: meta\ndescription: not a rule list\n")
        return d

    def test_load_rule_capabilities_classifies(self):
        d = self._rulesets_dir()
        java, allids = kt.load_rule_capabilities(d)
        self.assertEqual(java, {"java-ref", "java-dep"})
        self.assertEqual(allids, {"java-ref", "builtin-only", "java-dep"})
        self.assertEqual(kt.load_java_rule_ids(d), {"java-ref", "java-dep"})

    def test_diff_test_skips_confirmed_builtin_only(self):
        golden = [ruleset("rs", {
            "java-ref": {"incidents": [incident("file:///source/A.java", 10)]},
            "builtin-only": {"incidents": [incident("file:///app/x.properties", 0)]},
        })]
        actual = [ruleset("rs", {})]
        self.assertEqual(len(kt.diff_test("t", golden, actual, CFG)), 2)  # unscoped: both diverge
        cfg = dict(CFG); cfg["skip_rule_ids"] = {"builtin-only"}  # only confirmed builtin skipped
        self.assertEqual([d.rule for d in kt.diff_test("t", golden, actual, cfg)], ["java-ref"])

    def test_diff_test_does_not_skip_unknown_rule(self):
        # a rule not in the (incomplete) ruleset extract has unknown capability -> must be compared
        golden = [ruleset("rs", {"mystery-rule": {"incidents": [incident("file:///app/x.xml", 0)]}})]
        actual = [ruleset("rs", {})]
        cfg = dict(CFG); cfg["skip_rule_ids"] = {"some-other-builtin"}
        divs = kt.diff_test("t", golden, actual, cfg)
        self.assertEqual([d.rule for d in divs], ["mystery-rule"])

    def test_main_cli_builtin_gating_default(self):
        import tempfile, os, yaml
        td = tempfile.mkdtemp()
        rs_dir = self._rulesets_dir()
        ledger_f = os.path.join(td, "ledger.yaml")
        golden_f = os.path.join(td, "golden.yaml")
        actual_f = os.path.join(td, "actual.yaml")
        with open(ledger_f, "w") as f:
            yaml.safe_dump({"entries": []}, f)
        # golden has builtin incident; actual is empty -> builtin diverges
        data = [ruleset("rs", {"builtin-only": {"incidents": [incident("file:///app/x.properties", 0)]}})]
        with open(golden_f, "w") as f:
            yaml.safe_dump(data, f)
        with open(actual_f, "w") as f:
            yaml.safe_dump([ruleset("rs", {})], f)
        # By default (without --skip-builtin), builtin divergence is NOT skipped -> fails (code 1)
        rc_default = kt.main(["--ledger", ledger_f, "--test", "t",
                              "--golden", golden_f, "--actual", actual_f,
                              "--rulesets", rs_dir])
        self.assertEqual(rc_default, 1)
        # With --skip-builtin, builtin divergence is skipped -> passes (code 0)
        rc_skip = kt.main(["--ledger", ledger_f, "--test", "t",
                           "--golden", golden_f, "--actual", actual_f,
                           "--rulesets", rs_dir, "--skip-builtin"])
        self.assertEqual(rc_skip, 0)

if __name__ == "__main__":
    unittest.main()
