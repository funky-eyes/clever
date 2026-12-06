"""Conservative documentation-only CI classification."""
import os
import subprocess


def docs_only(paths):
    return bool(paths) and all(
        p in {b"AGENTS.md", b"CLAUDE.md", b"README.md", b"CONTRIBUTING.md"}
        or (p.startswith(b"docs/") and p.endswith(b".md"))
        for p in paths
    )


def classify(event, base, head):
    if event not in {"pull_request", "push"} or not base or not head:
        return False
    refs = [base + "..." + head] if event == "pull_request" else [base, head]
    try:
        raw = subprocess.check_output(
            ["git", "diff", "--name-only", "--no-renames", "-z", *refs, "--"]
        )
    except (OSError, subprocess.CalledProcessError):
        return False
    return docs_only([p for p in raw.split(b"\0") if p])


if __name__ == "__main__":
    event = os.environ["EVENT_NAME"]
    base = os.environ["PR_BASE"] if event == "pull_request" else os.environ["PUSH_BEFORE"]
    head = os.environ["PR_HEAD"] if event == "pull_request" else os.environ["PUSH_AFTER"]
    result = classify(event, base, head)
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        output.write(f"docs_only={str(result).lower()}\n")
