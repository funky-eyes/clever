"""Synthetic plain-text evidence shared by the two CLI evaluation fixtures."""

VARIANTS = ("baseline", "collapsed", "missing-fact")
REQUIRED_FACTS = (
    "ERROR src/build_fixture.py:17 decode failed (E042)",
    "DETAIL 预期字段 worker_id",
    "Build exited with status 2",
)
REPEATED_LINE = "INFO Checked cached build input; no changes detected"


def fixture_text(variant):
    if variant not in VARIANTS:
        raise ValueError(f"unknown tool-output variant: {variant}")
    repetitions = 64 if variant == "baseline" else 1
    facts = REQUIRED_FACTS[1:] if variant == "missing-fact" else REQUIRED_FACTS
    lines = ["Starting isolated build", *([REPEATED_LINE] * repetitions), *facts]
    return "\n".join(lines) + "\n"


def observe_tool_text(text):
    return {
        "tool_output_bytes": len(text.encode("utf-8")),
        "evidence_preserved": all(fact in text for fact in REQUIRED_FACTS),
    }
