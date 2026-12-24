#!/usr/bin/env python3
"""Look every runtime dependency up in the OSV database (osv.dev) and fail on any known vulnerability.

Needs no API key, unlike OWASP Dependency-Check's NVD download. Input: the file written by
  mvn dependency:list -DincludeScope=runtime -DoutputFile=<file>
An advisory that does not apply is acknowledged in .github/osv-ignore.txt, one id per line followed
by the reason; an ignored id that no longer matches anything fails too, so the list cannot rot.
"""
import json, re, sys, urllib.request

deps_file, ignore_file = sys.argv[1], sys.argv[2]
deps = sorted({m.groups() for m in (
    re.match(r"\s+([\w.\-]+):([\w.\-]+):jar:(?:[\w\-]+:)?([\w.\-]+):(?:compile|runtime)", line)
    for line in open(deps_file)) if m})
if not deps:
    sys.exit(f"no dependencies parsed from {deps_file}")

ignored = {}
for line in open(ignore_file):
    line = line.strip()
    if line and not line.startswith("#"):
        advisory, _, reason = line.partition(" ")
        if not reason.strip():
            sys.exit(f"{ignore_file}: {advisory} has no reason")
        ignored[advisory] = reason.strip()


def call(url, body=None):
    request = urllib.request.Request(url, data=json.dumps(body).encode() if body else None,
                                     headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.load(response)


queries = [{"package": {"ecosystem": "Maven", "name": f"{g}:{a}"}, "version": v} for g, a, v in deps]
results = call("https://api.osv.dev/v1/querybatch", {"queries": queries})["results"]
if len(results) != len(deps):
    sys.exit(f"OSV answered {len(results)} results for {len(deps)} dependencies")

found, used = [], set()
for (g, a, v), result in zip(deps, results):
    for vuln in result.get("vulns", []):
        if vuln["id"] in ignored:
            used.add(vuln["id"])
            continue
        detail = call("https://api.osv.dev/v1/vulns/" + vuln["id"])
        severity = detail.get("database_specific", {}).get("severity", "UNRATED")
        fixed = sorted({e["fixed"] for affected in detail.get("affected", [])
                        if affected.get("package", {}).get("name") == f"{g}:{a}"
                        for rng in affected.get("ranges", []) for e in rng.get("events", []) if "fixed" in e})
        found.append(f"{severity:9} {g}:{a}:{v}  {vuln['id']}  fixed in {', '.join(fixed) or 'no release'}  "
                     f"{detail.get('summary', '')[:100]}")

print(f"{len(deps)} runtime dependencies checked, {len(used)} advisories ignored with a reason")
stale = sorted(set(ignored) - used)
for advisory in stale:
    print(f"STALE IGNORE {advisory}: matches no current dependency, remove it")
for line in sorted(found):
    print(line)
sys.exit(1 if found or stale else 0)
