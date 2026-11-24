package icu.funkye.clever.governance;

/** Immutable exact millisecond event counts shared by local resilience policies. */
public final class RollingWindow {
    private static final RollingWindow EMPTY = new RollingWindow(null);
    private final Node root;

    private RollingWindow(Node root) {
        this.root = root;
    }

    public static RollingWindow empty() {
        return EMPTY;
    }

    public long size() {
        return calls(root);
    }

    public long failures() {
        return failures(root);
    }

    public long oldest() {
        if (root == null) throw new IllegalStateException("rolling window is empty");
        Node node = root;
        while (node.left() != null) node = node.left();
        return node.time();
    }

    public RollingWindow add(long time, boolean success) {
        return new RollingWindow(insert(root, time, success));
    }

    public RollingWindow retainFrom(long cutoffInclusive) {
        Node next = prune(root, cutoffInclusive);
        return next == root ? this : next == null ? EMPTY : new RollingWindow(next);
    }

    private record Node(
            long time,
            long priority,
            long localCalls,
            long localFailures,
            Node left,
            Node right,
            long calls,
            long failures) {
        Node(long time, long localCalls, long localFailures, Node left, Node right) {
            this(
                    time,
                    RollingWindow.priority(time),
                    localCalls,
                    localFailures,
                    left,
                    right,
                    localCalls + RollingWindow.calls(left) + RollingWindow.calls(right),
                    localFailures + RollingWindow.failures(left) + RollingWindow.failures(right));
        }
    }

    private static long calls(Node node) {
        return node == null ? 0 : node.calls();
    }

    private static long failures(Node node) {
        return node == null ? 0 : node.failures();
    }

    private static long priority(long value) {
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return value ^ (value >>> 31);
    }

    private static boolean higher(Node a, Node b) {
        int order = Long.compareUnsigned(a.priority(), b.priority());
        return order < 0 || (order == 0 && a.time() < b.time());
    }

    private static Node insert(Node node, long time, boolean success) {
        if (node == null) return new Node(time, 1, success ? 0 : 1, null, null);
        if (time == node.time())
            return new Node(
                    time, node.localCalls() + 1, node.localFailures() + (success ? 0 : 1), node.left(), node.right());
        if (time < node.time()) {
            Node left = insert(node.left(), time, success);
            Node next = new Node(node.time(), node.localCalls(), node.localFailures(), left, node.right());
            if (!higher(left, next)) return next;
            Node right = new Node(next.time(), next.localCalls(), next.localFailures(), left.right(), next.right());
            return new Node(left.time(), left.localCalls(), left.localFailures(), left.left(), right);
        }
        Node right = insert(node.right(), time, success);
        Node next = new Node(node.time(), node.localCalls(), node.localFailures(), node.left(), right);
        if (!higher(right, next)) return next;
        Node left = new Node(next.time(), next.localCalls(), next.localFailures(), next.left(), right.left());
        return new Node(right.time(), right.localCalls(), right.localFailures(), left, right.right());
    }

    private static Node prune(Node node, long cutoff) {
        if (node == null) return null;
        if (node.time() < cutoff) return prune(node.right(), cutoff);
        Node left = prune(node.left(), cutoff);
        return left == node.left()
                ? node
                : new Node(node.time(), node.localCalls(), node.localFailures(), left, node.right());
    }
}
