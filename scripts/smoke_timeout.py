"""Bound a smoke process when GNU timeout is unavailable (POSIX hosts)."""

import os
import signal
import subprocess
import sys


class Interrupted(Exception):
    def __init__(self, signum):
        self.signum = signum


def main(argv):
    if len(argv) < 4 or not argv[1].isdigit() or not argv[2].isdigit():
        return 2
    duration, grace = int(argv[1]), int(argv[2])
    if not 1 <= duration <= 180 or not 1 <= grace <= 30:
        return 2

    child = None
    pending_signal = None
    ready = False

    def interrupt(signum, _frame):
        nonlocal pending_signal
        if not ready:
            pending_signal = signum
        else:
            raise Interrupted(signum)

    for signum in (signal.SIGINT, signal.SIGTERM):
        signal.signal(signum, interrupt)
    # Give the child its own process group so cleanup includes descendants.
    child = subprocess.Popen(argv[3:], start_new_session=True)

    def terminate():
        try:
            os.killpg(child.pid, signal.SIGTERM)
        except ProcessLookupError:
            return False
        try:
            child.wait(timeout=grace)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(child.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            child.wait()
            return True
        return False

    try:
        ready = True
        if pending_signal is not None:
            raise Interrupted(pending_signal)
        result = child.wait(timeout=duration)
    except subprocess.TimeoutExpired:
        signal.signal(signal.SIGINT, signal.SIG_IGN)
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        return 137 if terminate() else 124
    except Interrupted as exc:
        # Ignore repeated shutdown signals while performing bounded cleanup.
        signal.signal(signal.SIGINT, signal.SIG_IGN)
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        terminate()
        return 128 + exc.signum
    return result if result >= 0 else 128 - result


if __name__ == "__main__":
    sys.exit(main(sys.argv))
