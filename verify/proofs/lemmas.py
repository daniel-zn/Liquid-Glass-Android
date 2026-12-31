"""Statements with unbounded inputs, proved by Z3: it finds no input that breaks them. Needs `pip install z3-solver`."""
import sys
from z3 import *

failed = False


def prove_that(what, claim, *given):
    global failed
    s = Solver()
    s.set("timeout", 30000)
    s.add(*given)
    s.add(Not(claim))
    r = s.check()
    print("proved " if r == unsat else "REFUTED" if r == sat else "UNKNOWN", what, s.model() if r == sat else "")
    failed |= r != unsat


def refuted(what, claim, *given):
    """For statements that are known not to hold: the counterexample is part of the record."""
    global failed
    s = Solver()
    s.add(*given)
    s.add(Not(claim))
    r = s.check()
    print("refuted" if r == sat else "UNEXPECTED", what, s.model() if r == sat else r)
    failed |= r != sat


# ---- the blur (glass.cpp). Weights sum to 65536: exhaustive.cpp --------------------------------------------

S, W, w, v, lo, hi = Ints("S W w v lo hi")
prove_that("convolution: a further weighted sample keeps the sum between lo and hi times the weights so far",
           And(lo * (W + w) <= S + w * v, S + w * v <= hi * (W + w)),
           w >= 0, lo <= v, v <= hi, lo * W <= S, S <= hi * W)
prove_that("convolution: so the result lies between its smallest and largest sample",
           And(lo <= (S + 32768) / 65536, (S + 32768) / 65536 <= hi), lo * 65536 <= S, S <= hi * 65536)
prove_that("convolution: and never leaves 32 bits", And(0 <= S + 32768, S + 32768 < 2 ** 32), 0 <= S, S <= 32640 * 65536)
a, b = Ints("a b")
prove_that("convolution: two samples fit 16 bits", a + b < 65536, 0 <= a, a <= 32640, 0 <= b, b <= 32640)

for n in range(1, 5):
    total = Int("total")
    up = 7 - 2 * n
    out = total * 2 ** up if up >= 0 else total / 2 ** -up
    prove_that(f"averaging {2 ** n} x {2 ** n} bytes: fits 16 bits, white stays white",
               And(total < 65536, out <= 32640, Implies(total == 255 * 4 ** n, out == 32640)),
               0 <= total, total <= 255 * 4 ** n)

# Small rows k = 0 .. rows - 1, each the average of F source rows, filtered with radius R in a ring of 2 R + 1 rows
k, R, F, rows, t, y, j = Ints("k R F rows t y j")
ring = 2 * R + 1
newest = If(k + R < rows - 1, k + R, rows - 1)
wanted = If(k + t < 0, 0, If(k + t > rows - 1, rows - 1, k + t))
prove_that("the ring still holds every row under the kernel", And(wanted <= newest, wanted > newest - ring),
           R >= 1, rows >= 1, 0 <= k, k < rows, -R <= t, t <= R)
# Between small rows k and k + 1 the output rows F/2 + k F + j are written; row k + 1 has been filtered by then
for n in range(1, 5):
    f = 2 ** n
    prove_that(f"in place, {f} rows at a time: no source row is overwritten before it was read", y < (k + 1 + R + 1) * f,
               R >= 1, k >= 0, 0 <= j, j < f, y == f / 2 + k * f + j)
prove_that("in place, row by row: likewise", y < k + R + 1, R >= 1, k >= 0, y == k)

# ---- geometry (GlassGeometry.kt), over the reals ---------------------------------------------------------------

bevel, refraction, t0, t1 = Reals("bevel refraction t0 t1")
bend = lambda x: (1 - x) * (1 - x)
prove_that("square bevel: refraction up to half the bevel never mirrors the picture",
           t0 * bevel + refraction * bend(t0) <= t1 * bevel + refraction * bend(t1),
           bevel > 0, 0 <= refraction, refraction <= bevel / 2, 0 <= t0, t0 <= t1, t1 <= 1)
refuted("... and more than that does", t0 * bevel + refraction * bend(t0) <= t1 * bevel + refraction * bend(t1),
        bevel == 10, refraction == 6, 0 <= t0, t0 < t1, t1 <= 1)

start, size = Reals("start size")
rec = Int("rec")
floor4 = lambda x: ToReal(ToInt(x / 4)) * 4
ceil4 = lambda x: -floor4(-x)
end = start + size
low = If(start <= 0, RealVal(1), ceil4(start + 1))
high = If(end >= ToReal(rec), ToReal(rec) - 1, floor4(end - 1))
mid = ((If(start > 0, start, RealVal(0))) + If(end < ToReal(rec), end, ToReal(rec))) / 2
mid = If(mid < 0, RealVal(0), If(mid > ToReal(rec), ToReal(rec), mid))
l, h = If(low <= high, low, mid), If(low <= high, high, mid)
prove_that("sampleRange: ordered and within the recording", And(0 <= l, l <= h, h <= ToReal(rec)), size >= 0, rec >= 2)
prove_that("sampleRange: a pixel inside the content, when there is room",
           Implies(low <= high, And(Or(start <= 0, l >= start + 1), Or(end >= ToReal(rec), h <= end - 1))), size >= 0, rec >= 2)

need = Int("need")
prove_that("lensMargin: a multiple of 16 that is enough, and at most 15 more",
           And((need + 15) / 16 * 16 % 16 == 0, (need + 15) / 16 * 16 >= need, (need + 15) / 16 * 16 <= need + 15), need >= 0)

sigma, limit = Reals("sigma limit")
scale = RealVal(1)
for _ in range(4):
    scale = If(sigma * scale >= limit, scale / 2, scale)
prove_that("blurScale, recordScale: the blur is at least half the limit wide wherever anything is saved",
           And(scale >= RealVal(1) / 16, Implies(scale < 1, sigma * scale >= limit / 2),
               Or(scale == RealVal(1) / 16, sigma * scale < limit)), sigma >= 0, limit > 0)

# ---- clocks and versions -------------------------------------------------------------------------------------------

p, q, d, m = Ints("p q d m")
raw = (p - q) % d
offset = If(raw > d / 2, raw - d, raw)
prove_that("LoopClock.offset: the short way round", And(2 * offset <= d, 2 * offset >= -d), d > 0)
# floorMod written out: p - q = loops * d + rest. The answer is a whole number of loops from p - q, and which
loops, rest = Ints("loops rest")
shown = If(rest > d / 2, rest - d, rest)
prove_that("LoopClock.offset: the same moment of the loop", q + shown - p == -If(rest > d / 2, loops + 1, loops) * d,
           d > 0, p - q == loops * d + rest, 0 <= rest, rest < d)
again = (p + m * d - q) % d
prove_that("LoopClock.offset: counting loops changes nothing (was: a position past the end resynced for ever)",
           again == raw, d > 0, Or(*[m == i for i in range(-3, 4)]))

a0, b0, da, db = Ints("a0 b0 da db")
prove_that("underlayVersion 31 a + b: a new picture in either is a new version, as long as versions only rise",
           31 * (a0 + da) + b0 + db > 31 * a0 + b0, da >= 0, db >= 0, da + db > 0)
refuted("... which a version that falls would break", 31 * (a0 + da) + b0 + db != 31 * a0 + b0, da == 1, db < 0, a0 >= 0, b0 + db >= 0)

fails = Int("fails")
wait = lambda f: If(f <= 0, 0, If(f >= 6, 2000, If(f == 1, 100, If(f == 2, 200, If(f == 3, 400, If(f == 4, 800, 1600))))))
prove_that("retryDelay: never shorter after another failure, at most 2 s", And(wait(fails) <= wait(fails + 1), wait(fails) <= 2000), fails >= 0)

sys.exit(failed)
