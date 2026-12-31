// How often can a frame go through the same glass? Glass refers to the glass behind it, which refers to the glass
// behind that: every way that leads there is drawn. Contents.kt counts the ways and leaves out what is too much.
//
// Checked for N glass views over each other in every state they can get to by any sequence of changes: in each frame
// any of them are recorded again (it moved, something came or went), each over any choice of the glass behind it.
// Views are drawn from the back to the front, so what a recording refers to is final when it is made; glass that
// isn't recorded again finds out in the next frame that what it refers to has grown. With M = Contents.most:
// - no glass is ever drawn over more than M * M ways;
// - when nothing changes any more, recording ends after a few frames, with no more than M ways.
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <string>
#include <unordered_set>
#include <vector>

constexpr int N = 5;  // exhaustively
constexpr int Most = 16;  // in the example

struct State {
    uint32_t refs[Most] = {}, left[Most] = {};  // the glass behind it that is referred to, and that is left out
    int count[Most], then[Most];  // the ways as noted now, and when it was recorded
    uint64_t key() const {
        uint64_t k = 0;
        for (int i = 1; i < N; i++) k = ((k << i | refs[i]) << i | left[i]) << 8 | uint64_t(count[i] - 1) << 4 | uint64_t(then[i] - 1);
        return k;
    }
    bool operator==(const State& o) const { return key() == o.key(); }
};

struct Model {
    int most;
    bool through;  // count through all that is behind, or only take what that has noted
    int views = N;

    int noted(State& s, int i) const {
        int n = 1;
        for (int j = 0; j < i; j++) if (s.refs[i] >> j & 1) n += through ? noted(s, j) : s.count[j];
        return s.count[i] = n;
    }
    bool out_of_bounds(State& s, int i) const {
        int n = noted(s, i);
        if (n > most) return n > s.then[i];
        if (!s.left[i]) return false;
        for (int j = 0; j < i; j++) if (s.left[i] >> j & 1) n += through ? noted(s, j) : s.count[j];
        return n <= most;
    }
    // want[i]: the glass behind i if that is recorded again, else -1
    void frame(State& s, const int* want) const {
        bool again[Most];
        for (int i = 0; i < views; i++) again[i] = want[i] >= 0 || out_of_bounds(s, i);
        for (int i = 0; i < views; i++) {
            if (!again[i]) continue;
            int keep = want[i] >= 0 ? want[i] : s.refs[i] | s.left[i], out = 0, ways[Most] = {}, sum = 1;
            for (int j = 0; j < i; j++) if (keep >> j & 1) sum += ways[j] = through ? noted(s, j) : s.count[j];
            while (sum > most && keep) {
                int worst = int(std::max_element(ways, ways + Most) - ways);
                sum -= ways[worst];
                ways[worst] = 0;
                keep &= ~(1 << worst);
                out |= 1 << worst;
            }
            s.refs[i] = uint32_t(keep);
            s.left[i] = uint32_t(out);
            s.count[i] = s.then[i] = sum;
        }
    }
};

int really(const State& s, int views = N) {
    int n[Most], worst = 0;
    for (int i = 0; i < views; i++) {
        n[i] = 1;
        for (int j = 0; j < i; j++) if (s.refs[i] >> j & 1) n[i] += n[j];
        worst = std::max(worst, n[i]);
    }
    return worst;
}

std::string text(const State& s) {
    std::string t;
    for (int i = 0; i < N; i++) {
        t += i ? " {" : "{";
        for (int j = 0; j < i; j++) if (s.refs[i] >> j & 1) t += char('0' + j);
        t += '}';
    }
    return t;
}

bool holds(const Model& m, uint64_t& frames, int& longest, int& worst, std::string& why) {
    State start;
    std::fill_n(start.count, Most, 1);
    std::fill_n(start.then, Most, 1);
    std::unordered_set<uint64_t> seen{start.key()};
    std::vector<State> todo{start};
    const int nothing[N] = {-1, -1, -1, -1, -1};
    while (!todo.empty()) {
        const State state = todo.back();
        todo.pop_back();
        State rest = state, before;
        for (int n = 0;; n++) {
            before = rest;
            m.frame(rest, nothing);
            frames++;
            if (really(rest) > m.most * m.most || n > 50) { why = text(state) + " became " + text(rest) + " by itself"; return false; }
            if (rest == before) { longest = std::max(longest, n); break; }
        }
        if (really(rest) > m.most) { why = text(rest) + " at rest"; return false; }
        int want[N] = {-1, -1, -1, -1, -1};
        for (;;) {
            State now = state;
            m.frame(now, want);
            frames++;
            worst = std::max(worst, really(now));
            if (really(now) > m.most * m.most) { why = text(state) + " became " + text(now); return false; }
            if (seen.insert(now.key()).second) todo.push_back(now);
            int i = 0;
            while (i < N && ++want[i] == 1 << i) want[i++] = -1;
            if (i == N) break;
        }
    }
    return true;
}

// Ten views, M = 4: every second one stays as it is, the glass behind each of those is recorded again. What the ones
// that stay have noted is old by then; whoever goes by that takes too much, and more so with every such pair.
int example(bool through) {
    Model m{4, through, 10};
    State s;
    std::fill_n(s.count, Most, 1);
    std::fill_n(s.then, Most, 1);
    const int before[Most] = {0, 0, 0, 0, 0, 0b11000, 0, 0, 0b11000000, 0};
    m.frame(s, before);
    const int after[Most] = {-1, -1, -1, 0b111, 0b111, -1, 0b100000, 0b100000, -1, 0b100000000};
    m.frame(s, after);
    return really(s, 10);
}

int main() {
    bool failed = false;
    for (int most = 1; most <= 3; most++) {
        uint64_t frames = 0;
        int longest = 0, worst = 0;
        std::string why;
        bool ok = holds({most, true}, frames, longest, worst, why);
        printf("%s  at most %d ways (there are %d), %d at rest, %d frames after the last change (%llu frames of %d glass views) %s\n",
               ok ? "proved " : "REFUTED", most * most, worst, most, longest, static_cast<unsigned long long>(frames), N, why.c_str());
        failed |= !ok;
    }
    int through = example(true), noted = example(false);
    printf("%s  only counting what the glass behind has noted: %d ways with M = 4, instead of %d\n",
           noted > 16 && through <= 16 ? "refuted" : "NEEDLESS", noted, through);
    return failed || noted <= 16 || through > 16;
}
