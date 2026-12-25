"""Run one dedicated database suite and report its hits across the Maven reactor."""
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

module, suite = sys.argv[1:]
target = Path(module) / "target"
maven = ["mvn", "-B", "-ntp", "-pl", module, "-am"]

# Upstream modules have no matching tests. Check the selected module explicitly
# so a stale selector cannot silently remove a suite from CI.
subprocess.run([*maven, f"-Dtest={suite}", "-Dsurefire.failIfNoSpecifiedTests=false", "test"], check=True)
reports = list((target / "surefire-reports").glob(f"TEST-*.{suite}.xml"))
if len(reports) != 1:
    raise SystemExit(f"Expected one Surefire report for {suite}, found {len(reports)}")
result = ET.parse(reports[0]).getroot()
counts = {key: int(result.attrib[key]) for key in ("tests", "skipped", "errors", "failures")}
if counts["tests"] < 1 or any(counts[key] for key in ("skipped", "errors", "failures")):
    raise SystemExit(f"{suite} must run without skips or failures. Got {counts}")

# The dialect's agent also records hits in JDBC and other dependencies. Run
# report after the tests finish so every module reads the same execution data.
data = (target / "jacoco.exec").resolve()
if not data.is_file() or not data.stat().st_size:
    raise SystemExit(f"Missing JaCoCo execution data for {suite}")
subprocess.run([*maven, f"-Djacoco.dataFile={data}", "jacoco:report"], check=True)

for directory in (target, Path("persistence/jdbc/target")):
    report = directory / "site/jacoco/jacoco.xml"
    lines = ET.parse(report).find("counter[@type='LINE']")
    if lines is None or int(lines.attrib["covered"]) < 1:
        raise SystemExit(f"No covered lines in {report} for {suite}")
