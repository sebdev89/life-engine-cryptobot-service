import copy
import importlib.util
import os
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("pov_github_pr", os.path.join(HERE, "..", "pov-github-pr.py"))
pov = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pov)


def user(login, uid, kind="User"):
    return {"__typename": kind, "login": login, "databaseId": uid}


def conn(*nodes, more=False):
    return {"pageInfo": {"hasNextPage": more}, "nodes": list(nodes)}


def check(name, conclusion, status="COMPLETED"):
    return {"__typename": "CheckRun", "name": name, "status": status, "conclusion": conclusion}


BASE = {
    "nameWithOwner": "acme/widget", "isPrivate": False, "defaultBranchRef": {"name": "main"},
    "pullRequest": {
        "url": "https://github.com/acme/widget/pull/7", "title": "Fix the widget", "merged": True,
        "mergedAt": "2026-12-01T10:00:00Z", "baseRefName": "main", "mergeCommit": {"oid": "b" * 40},
        "author": user("ana", 1), "mergedBy": user("max", 2), "latestReviews": conn(),
        "closingIssuesReferences": conn({"url": "https://github.com/acme/widget/issues/3", "author": user("ida", 3)}),
        "commits": conn({"commit": {"message": "Fix\n\nCo-Authored-By: Claude <x@example.com>"}}),
        "head": {"nodes": [{"commit": {"oid": "a" * 40, "statusCheckRollup": {"contexts": conn(check("ci", "SUCCESS"))}}}]},
    },
}


def run(**changes):
    r = copy.deepcopy(BASE)
    for k, v in changes.items():
        if k == "checks":
            r["pullRequest"]["head"]["nodes"][0]["commit"]["statusCheckRollup"] = v and {"contexts": v}
        else:
            r["pullRequest"][k] = v
    return pov.evaluate(r)


class GithubPr(unittest.TestCase):
    def test_accepted_by_a_third_party(self):
        out = run()
        self.assertTrue(out["accepted"], out["reasons"])
        self.assertEqual(out["proposedValueEvent"]["contributions"], [
            {"identityId": "gh-3", "role": "SPECIFIER"}, {"identityId": "gh-1", "role": "IMPLEMENTER"},
            {"identityId": "gh-2", "role": "REVIEWER"}])
        self.assertEqual(out["declaredAgents"], ["Claude"])
        self.assertEqual(out["evidenceHash"], run()["evidenceHash"])

    def test_deployed_and_running_are_never_claimed(self):
        self.assertEqual(sorted(run()["evidence"]["stages"]), ["ACCEPTED", "CHECKED", "MERGED"])

    def test_self_merge_is_not_acceptance(self):
        out = run(mergedBy=user("ana", 1))
        self.assertFalse(out["accepted"])
        self.assertIsNone(out["proposedValueEvent"])

    def test_self_merge_with_a_maintainer_approval_is(self):
        review = {"state": "APPROVED", "authorAssociation": "MEMBER", "author": user("max", 2)}
        self.assertTrue(run(mergedBy=user("ana", 1), latestReviews=conn(review))["accepted"])

    def test_approval_without_write_level_does_not_count(self):
        review = {"state": "APPROVED", "authorAssociation": "CONTRIBUTOR", "author": user("bob", 4)}
        self.assertFalse(run(mergedBy=user("ana", 1), latestReviews=conn(review))["accepted"])

    def test_a_bot_merge_is_not_human_acceptance(self):
        self.assertFalse(run(mergedBy=user("merge-bot", 9, "Bot"))["accepted"])

    def test_checks_missing_failed_or_pending(self):
        for c in (None, conn(check("ci", "FAILURE")), conn(check("ci", "SUCCESS"), check("e2e", None, "IN_PROGRESS")),
                  conn(check("ci", "SKIPPED"))):
            self.assertFalse(run(checks=c)["accepted"])

    def test_unmerged_or_other_branch(self):
        self.assertFalse(run(merged=False, mergeCommit=None, mergedAt=None)["accepted"])
        self.assertFalse(run(baseRefName="dev")["accepted"])

    def test_a_bot_author_is_rejected(self):
        self.assertFalse(run(author=user("dep-bot", 8, "Bot"))["accepted"])

    def test_truncated_data_is_refused(self):
        with self.assertRaises(pov.SourceError):
            run(checks=conn(check("ci", "SUCCESS"), more=True))


if __name__ == "__main__":
    unittest.main()
