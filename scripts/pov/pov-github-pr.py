#!/usr/bin/env python3
"""pov-github-pr.py — was this pull request, in ANY GitHub repository, accepted by someone other than its author?

Read-only prototype. It reads one public pull request and prints the facts GitHub reports, a verdict per
stage and the ValueEvent those facts would support. It records nothing, signs nothing and pays nothing.

  scripts/pov/pov-github-pr.py https://github.com/<owner>/<repo>/pull/<n>

Proposed policy `pov/acceptance/github-pr/v1`. It is NOT the five-stage `pov/acceptance/v1`: GitHub cannot show
that someone else's software was deployed or is running, so those two stages are not claimed.

  MERGED    merged into the repository's default branch
  CHECKED   the head commit has at least one successful check and none failed or pending
  ACCEPTED  a human other than the author merged it, or approved it with write-level association

Who contributed, from GitHub data only: the author (IMPLEMENTER), whoever accepted it (REVIEWER) and the human who
opened an issue the PR closes (SPECIFIER). `Co-Authored-By` / `Agent` trailers are self-declared: they are
listed as `declaredAgents` and get no units.

Identities use GitHub's numeric user id (`gh-<id>`): a login can be renamed. Being named here is not consent to
be published or paid.

Uses `gh api` (GET and one GraphQL query). Exit: 0 accepted · 3 not accepted · 1 the source failed.
Tests: POV_FIXTURE=<file> replaces GitHub.
"""
import hashlib
import json
import os
import re
import subprocess
import sys

POLICY = "pov/acceptance/github-pr/v1"
WRITE_LEVEL = {"OWNER", "MEMBER", "COLLABORATOR"}
OK_CHECKS = {"SUCCESS", "NEUTRAL", "SKIPPED"}
TRAILER = re.compile(r"^(?:Co-Authored-By|Agent):\s*(.+?)\s*(?:<[^>]*>)?\s*$", re.M | re.I)
URL = re.compile(r"^https://github\.com/([A-Za-z0-9-]+)/([A-Za-z0-9._-]+)/pull/(\d+)/?$")
ACTOR = "{ __typename login ... on User { databaseId } ... on Bot { databaseId } }"
QUERY = """query($o:String!,$r:String!,$n:Int!){ repository(owner:$o,name:$r){ nameWithOwner isPrivate defaultBranchRef{name}
 pullRequest(number:$n){ url title merged mergedAt baseRefName mergeCommit{oid} author%(a)s mergedBy%(a)s
  latestReviews(first:100){ pageInfo{hasNextPage} nodes{ state authorAssociation author%(a)s } }
  closingIssuesReferences(first:10){ pageInfo{hasNextPage} nodes{ url author%(a)s } }
  commits(first:100){ pageInfo{hasNextPage} nodes{ commit{ message } } }
  head: commits(last:1){ nodes{ commit{ oid statusCheckRollup{ contexts(first:100){ pageInfo{hasNextPage} nodes{
    __typename ... on CheckRun { name status conclusion } ... on StatusContext { context state } } } } } } } } } }""" % {"a": ACTOR}


class SourceError(Exception):
    pass


def fetch(owner, repo, number):
    if os.environ.get("POV_FIXTURE"):
        with open(os.environ["POV_FIXTURE"], encoding="utf-8") as f:
            data = json.load(f)
    else:
        try:
            out = subprocess.run(["gh", "api", "graphql", "-f", f"query={QUERY}", "-f", f"o={owner}", "-f", f"r={repo}",
                                  "-F", f"n={number}"], capture_output=True, text=True, timeout=60)
        except (OSError, subprocess.TimeoutExpired) as ex:
            raise SourceError(str(ex)) from ex
        if out.returncode:
            raise SourceError(out.stderr.strip()[:300])
        data = json.loads(out.stdout)
    repository = (data.get("data") or {}).get("repository")
    if not repository or not repository.get("pullRequest"):
        raise SourceError("pull request not found")
    if repository["isPrivate"]:
        raise SourceError("private repository: a third party could not verify the evidence")
    return repository


def is_human(actor):
    return bool(actor) and actor.get("__typename") == "User"


def identity(actor):
    return f"gh-{actor['databaseId']}"


def complete(connection):
    """A truncated list could hide a failed check or a contributor: refuse instead of guessing."""
    if connection.get("pageInfo", {}).get("hasNextPage"):
        raise SourceError("the pull request has more data than this prototype reads")
    return connection["nodes"]


def checks(pr):
    head = pr["head"]["nodes"][0]["commit"]
    rollup = head.get("statusCheckRollup")
    out = []
    for c in complete(rollup["contexts"]) if rollup else []:
        if c["__typename"] == "CheckRun":
            result = c["conclusion"] if c["status"] == "COMPLETED" else "PENDING"
            out.append({"name": c["name"], "result": result or "PENDING"})
        else:
            out.append({"name": c["context"], "result": c["state"]})
    return head["oid"], sorted(out, key=lambda c: (c["name"], c["result"]))


def acceptors(pr):
    """Humans other than the author who merged it or approved it with write-level association."""
    author = (pr.get("author") or {}).get("login")
    found = {}
    if is_human(pr.get("mergedBy")) and pr["mergedBy"]["login"] != author:
        found[identity(pr["mergedBy"])] = {"actor": pr["mergedBy"], "by": ["merge"]}
    for r in complete(pr["latestReviews"]):
        a = r.get("author")
        if r["state"] == "APPROVED" and r["authorAssociation"] in WRITE_LEVEL and is_human(a) and a["login"] != author:
            found.setdefault(identity(a), {"actor": a, "by": []})["by"].append("approval")
    return [found[k] for k in sorted(found)]


def evaluate(repository):
    pr = repository["pullRequest"]
    head, results = checks(pr)
    accepted_by = acceptors(pr) if pr["merged"] else []
    default = (repository.get("defaultBranchRef") or {}).get("name")
    stages = {
        "MERGED": bool(pr["merged"] and pr["mergeCommit"] and pr["baseRefName"] == default),
        "CHECKED": any(c["result"] == "SUCCESS" for c in results) and all(c["result"] in OK_CHECKS for c in results),
        "ACCEPTED": bool(accepted_by),
    }
    reasons = []
    if not stages["MERGED"]:
        reasons.append("MERGED: not merged into the default branch")
    if not stages["CHECKED"]:
        bad = [f"{c['name']}={c['result']}" for c in results if c["result"] not in OK_CHECKS]
        reasons.append("CHECKED: " + (", ".join(bad) if bad else "no successful check on the head commit"))
    if not stages["ACCEPTED"]:
        reasons.append("ACCEPTED: no human other than the author merged it or approved it with write-level association")
    if not is_human(pr.get("author")):
        reasons.append("AUTHOR: not a GitHub user; an agent needs a registered identity with a wallet")

    people = {}
    contributions = []

    def credit(actor, role):
        people[identity(actor)] = {"id": identity(actor), "login": actor["login"]}
        entry = {"identityId": identity(actor), "role": role}
        if entry not in contributions:
            contributions.append(entry)

    issues = complete(pr["closingIssuesReferences"])
    for i in sorted(issues, key=lambda i: i["url"]):
        if is_human(i.get("author")):
            credit(i["author"], "SPECIFIER")
    if is_human(pr.get("author")):
        credit(pr["author"], "IMPLEMENTER")
    for a in accepted_by:
        credit(a["actor"], "REVIEWER")
    messages = "\n".join(n["commit"]["message"] for n in complete(pr["commits"]))

    evidence = {
        "policy": POLICY,
        "repository": repository["nameWithOwner"],
        "pullRequest": pr["url"],
        "headCommit": head,
        "mergeCommit": (pr["mergeCommit"] or {}).get("oid"),
        "mergedAt": pr["mergedAt"],
        "stages": stages,
        "checks": results,
        "acceptedBy": [{"id": identity(a["actor"]), "by": sorted(a["by"])} for a in accepted_by],
        "closes": sorted(i["url"] for i in issues),
    }
    canonical = json.dumps(evidence, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    digest = "sha256:" + hashlib.sha256(canonical.encode()).hexdigest()
    ok = not reasons
    number = pr["url"].rstrip("/").split("/")[-1]
    return {
        "accepted": ok,
        "reasons": reasons,
        "evidence": evidence,
        "evidenceHash": digest,
        "people": [people[k] for k in sorted(people)],
        "declaredAgents": sorted({t.strip() for t in TRAILER.findall(messages)}),
        "notClaimed": ["DEPLOYED", "RUNNING"],
        "proposedValueEvent": None if not ok else {
            "projectId": repository["nameWithOwner"],
            "taskId": f"PR-{number}",
            "title": pr["title"][:200],
            "artifact": {"commitSha": pr["mergeCommit"]["oid"], "prUrl": pr["url"]},
            "acceptance": {"policy": POLICY, "source": "github", "environment": "github", "stages": stages,
                           "evidenceRef": digest, "acceptedAt": pr["mergedAt"]},
            "contributions": contributions,
            "distributionPolicy": "pov/equal-split/v1",
        },
    }


def main(argv):
    m = URL.match(argv[1]) if len(argv) == 2 else None
    if not m:
        print("usage: pov-github-pr.py https://github.com/<owner>/<repo>/pull/<n>", file=sys.stderr)
        return 1
    try:
        result = evaluate(fetch(m[1], m[2], int(m[3])))
    except SourceError as ex:
        print(f"pov-github-pr: {ex}", file=sys.stderr)
        return 1
    print(json.dumps(result, indent=2, ensure_ascii=False))
    return 0 if result["accepted"] else 3


if __name__ == "__main__":
    sys.exit(main(sys.argv))
