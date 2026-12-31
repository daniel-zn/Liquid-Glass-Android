"""
Can glass recordings refer to each other in a circle? HWUI follows one until its stack overflows.

Checked for every view tree of up to N views, every choice of which of them are glass and every choice of backdrop
source, with the rules of BackdropCapture: what one glass's recording refers to. (That it copies more of it when
there is too much glass only takes references away.) Then with each rule left out in turn, which has to give a
circle, or the rule would be needless and this check worthless.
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


def references(parent, kids, glass, source, me, rules):
    """The nodes in me's recording. ('view', v): v's own node, ('back', v): the node of its background."""
    out = []
    up = path(parent, me)
    if source in up[1:]:
        # drawLevel: from the source down to me, each level without the branch I am in ...
        for i in range(up.index(source), 0, -1):
            host, branch = up[i], up[i - 1]
            out.append(("back", host))
            for c in kids[host]:
                if c == branch:
                    continue
                if c > branch and "behind only" in rules:  # ... and without what is in front of me
                    continue
                out.append(("view", c))
        return out
    holds_glass = lambda v: any(v in path(parent, g) for g in glass)

    def copy(v):
        """Without any glass: what holds some is copied child by child, the rest referred to."""
        if v not in glass or "no glass background" not in rules:
            out.append(("back", v))
        for c in kids[v]:
            copy(c) if holds_glass(c) else out.append(("view", c))
    if source > me and "plain when in front" in rules:
        copy(source)
        return out
    return [("back", source)] + [("view", c) for c in kids[source]]


def circle(parent, glass, sources, rules):
    n = len(parent)
    kids = [[c for c in range(n) if parent[c] == v] for v in range(n)]
    edges = {}
    for v in range(n):
        edges["view", v] = [("back", v)] + [("view", c) for c in kids[v]]
        edges["back", v] = references(parent, kids, glass, sources[v], v, rules) if v in glass else []
    state = {}

    def visit(x):
        state[x] = 1
        for y in edges[x]:
            if state.get(y) == 1 or (y not in state and visit(y)):
                return True
        state[x] = 2
        return False
    return any(x not in state and visit(x) for x in edges)


def search(rules, n):
    count = 0
    for size in range(2, n + 1):
        for parent in trees(size):
            for r in range(1, size):
                for glass in itertools.combinations(range(1, size), r):
                    for chosen in itertools.product(range(size), repeat=r):
                        count += 1
                        # Glass that names its own view as its source takes the parent
                        sources = {g: parent[g] if s == g and "not itself" in rules else s for g, s in zip(glass, chosen)}
                        if circle(parent, set(glass), sources, rules):
                            return count, (parent, sources)
    return count, None


RULES = {"behind only", "plain when in front", "no glass background", "not itself"}
count, found = search(RULES, N)
print("REFUTED" if found else "proved ", f"no recordings form a circle, in all {count} trees of up to {N} views", found or "")
failed = found is not None
for rule in sorted(RULES):
    count, found = search(RULES - {rule}, min(N, 5))
    print("refuted" if found else "UNEXPECTED", f"without '{rule}':", f"parents {found[0]}, glass and its source {found[1]}" if found else "no circle")
    failed |= found is None
sys.exit(failed)
