"""
Can glass recordings refer to each other in a circle? HWUI follows one until its stack overflows.

Checked for every view tree of up to N views, every choice of which of them are glass, every choice of backdrop
source and every choice of views that the window leaves out (hidden, or outside of their parent), with the rules
of BackdropCapture for what one glass's recording refers to. A view that was only just moved out of its parent may
still be in the display list of that; every choice of these is checked, too. In each frame, starting from the
window's root:

- no node is reached that wasn't brought up to date for this frame. The node of a view that the window leaves out
  keeps what it held at some earlier time, which can be anything, also views that have moved since;
- no node leads back to itself.

The first makes what happened before irrelevant, so this holds after any sequence of changes. (That a recording
copies more when there is too much glass only takes references away.) Then with each rule left out in turn, which
has to go wrong, or the rule would be needless and this check worthless.
"""
import itertools
import sys

N = int(sys.argv[1]) if len(sys.argv) > 1 else 5


def trees(n):
    """Parents of views 0 .. n - 1 in the order they are drawn: each is a child of the one before or of its ancestors."""
    def grow(parent):
        i = len(parent)
        if i == n:
            yield tuple(parent)
            return
        p = i - 1
        while p is not None:
            yield from grow(parent + [p])
            p = parent[p]
    yield from grow([None])


def path(parent, v):
    out = [v]
    while parent[out[-1]] is not None:
        out.append(parent[out[-1]])
    return out


def references(up, kids, holds, glass, left_out, drawn, source, me, rules):
    """The nodes in me's recording ('view', v: v's own node, 'back', v: that of its background), and whether the
    recording itself keeps them up to date: it is made again when something changes in a source it has copied."""
    out = []
    shown = lambda v: v not in left_out or "only what is drawn" not in rules
    if source in up[me][1:]:
        # drawLevel: from the source down to me, each level without the branch I am in ...
        for i in range(up[me].index(source), 0, -1):
            host, branch = up[me][i], up[me][i - 1]
            out.append(("back", host))
            for c in kids[host]:
                if c > branch and "behind only" in rules:  # ... and without what is in front of me
                    break
                if c != branch and shown(c):
                    out.append(("view", c))
        return out, False

    def copy(v):
        """Without any glass: what holds some is copied child by child, the rest referred to."""
        if v not in glass or "no glass background" not in rules:
            out.append(("back", v))
        for c in kids[v]:
            if shown(c):
                copy(c) if holds[c] else out.append(("view", c))
    if (source > me and "plain when in front" in rules) or (source not in drawn and "plain when not drawn" in rules):
        copy(source)
        return out, True
    return [("back", source)] + [("view", c) for c in kids[source] if shown(c)], False


def wrong(n, up, kids, holds, glass, sources, left_out, listed, rules):
    drawn = {v for v in range(n) if not left_out.intersection(up[v])}
    unlisted = left_out - listed
    fresh = {v for v in range(n) if not unlisted.intersection(up[v])} if "follow what was moved out" in rules else drawn
    kept = set()  # up to date without the window

    def below(x):
        kind, v = x
        if kind == "view":
            return [("back", v)] + [("view", c) for c in kids[v] if c not in unlisted]
        if v not in glass:
            return []
        refs, own = references(up, kids, holds, glass, left_out, drawn, sources[v], v, rules)
        if own:
            for kind, r in refs:
                kept.update(d for d in range(n) if (d == r if kind == "back" else r in up[d]))
        return refs
    state = {}

    def visit(x):
        state[x] = 1
        if x[1] not in fresh and x[1] not in kept:
            return "old node"
        for y in below(x):
            if state.get(y) == 1:
                return "circle"
            if y not in state:
                found = visit(y)
                if found:
                    return found
        state[x] = 2
    return visit(("view", 0))


def search(rules, n):
    count = 0
    for size in range(2, n + 1):
        subsets = [frozenset(s) for r in range(size) for s in itertools.combinations(range(1, size), r)]
        for parent in trees(size):
            up = [path(parent, v) for v in range(size)]
            kids = [[c for c in range(size) if parent[c] == v] for v in range(size)]
            for glass in subsets[1:]:
                holds = [any(v in up[g] for g in glass) for v in range(size)]
                for chosen in itertools.product(range(size), repeat=len(glass)):
                    # Glass that names its own view as its source takes the parent
                    sources = {g: parent[g] if s == g and "not itself" in rules else s for g, s in zip(sorted(glass), chosen)}
                    for left_out in subsets:
                        for r in range(len(left_out) + 1):
                            for listed in itertools.combinations(sorted(left_out), r):
                                count += 1
                                what = wrong(size, up, kids, holds, glass, sources, left_out, set(listed), rules)
                                if what:
                                    return count, (what, parent, sources, set(left_out), set(listed))
    return count, None


RULES = {"behind only", "plain when in front", "plain when not drawn", "only what is drawn", "no glass background", "not itself",
         "follow what was moved out"}
count, found = search(RULES, N)
print("REFUTED" if found else "proved ", f"no circle and no old node in any frame, in all {count} cases of up to {N} views", found or "")
failed = found is not None
for rule in sorted(RULES):
    count, found = search(RULES - {rule}, N)
    print("refuted" if found else "UNEXPECTED", f"without '{rule}':", "{}; parents {}, glass and its source {}, left out {}, of these still listed {}".format(*found) if found else "nothing went wrong")
    failed |= found is None
sys.exit(failed)
