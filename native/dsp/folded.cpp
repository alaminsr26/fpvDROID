#include "folded.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace kp {

namespace {
double sinc(double x) { return std::fabs(x) < 1e-9 ? 1 : std::sin(M_PI * x) / (M_PI * x); }
// the turns from (-0.5, 0.5]
inline float turns_of(float y, float x) {
  const float ax = std::fabs(x), ay = std::fabs(y);
  const float mx = ax > ay ? ax : ay, mn = ax > ay ? ay : ax;
  const float a = mn / (mx + 1e-20f), s = a * a;
  float r = ((-0.0464964749f * s + 0.15931422f) * s - 0.327622764f) * s * a + a;
  r = ay > ax ? 1.57079637f - r : r;
  r = x < 0 ? 3.14159274f - r : r;
  return (y < 0 ? -r : r) * 0.159154943f;
}
inline float dot(const float *a, const float *b, int n) {
  float s = 0;
  for (int i = 0; i < n; i++) s += a[i] * b[i];
  return s;
}
}  // namespace

Folded::Folded(double shift_hz, bool colour) : _shift(static_cast<float>(shift_hz / 1e6)), _colour(colour) {
  constexpr double step = static_cast<double>(kSubTurns) / kSubSamples;
  double sum = 0;
  std::array<double, kNotch> low;  // the colour's low-pass, 0.5 MHz either way
  for (int i = 0; i < kNotch; i++) {
    const double k = i - kNotch / 2;
    low[i] = sinc(2 * 0.5 / 5 * k) * (0.54 + 0.46 * std::cos(2 * M_PI * k / (kNotch + 1)));
    sum += low[i];
  }
  for (int i = 0; i < kNotch; i++) {
    const double a = 2 * M_PI * step * (i - kNotch / 2);
    _bc[i] = static_cast<float>(std::cos(a) * low[i] / sum);
    _bs[i] = static_cast<float>(-std::sin(a) * low[i] / sum);
  }
  // The interpolators, from their responses: 1 / sinc (the averaging over a sample undone), and flat
  constexpr int n = kUp * kInterp;
  for (int kind = 0; kind < 2; kind++) {
    std::array<double, n> h;
    double dc = 0;
    for (int i = 0; i < n; i++) {
      const double t = (i - (n - 1) / 2.0) / kUp;  // in input samples
      constexpr int kF = 200;
      double a = 0;
      for (int f = 0; f < kF; f++) {
        const double mhz = (f + 0.5) / kF * 2.5;
        const double edge = mhz < 2.1 ? 1 : 0.5 + 0.5 * std::cos(M_PI * (mhz - 2.1) / 0.4);
        a += edge * (kind ? 1 : 1 / sinc(mhz / 5)) * std::cos(2 * M_PI * mhz / 5 * t) / kF;
      }
      h[i] = a * (0.54 + 0.46 * std::cos(2 * M_PI * (i - (n - 1) / 2.0) / n));
      dc += h[i];
    }
    for (int i = 0; i < n; i++)
      (kind ? _flat : _up)[i % kUp][kInterp - 1 - i / kUp] = static_cast<float>(h[i] / dc * kUp);
  }
  for (int i = 0; i < kSubSamples; i++) {
    _down_c[i] = static_cast<float>(std::cos(2 * M_PI * step * i));
    _down_s[i] = static_cast<float>(-std::sin(2 * M_PI * step * i));
  }
  // An output lies (n - 1) / 2 outputs before its number: its subcarrier there, at its own size again
  const double gain = 2 / sinc(step);
  for (int i = 0; i < kSubSamples * kUp; i++) {
    const double a = 2 * M_PI * step * (i - (n - 1) / 2.0) / kUp;
    _back_c[i] = static_cast<float>(gain * std::cos(a));
    _back_s[i] = static_cast<float>(-gain * std::sin(a));
  }
  _d.assign(kNotch - 1 + kChunk, 0.f);
  _y.assign(kInterp - 1 + kChunk, 0.f);
  _cr = _ci = _y;
  _turn.resize(kChunk);
  _w.assign(2 * kLate + kChunk, 0.f);
  _hs.assign(2 * kLate + kChunk, 0);
  _seen.assign(kRing, 0);
  _re.assign(kTipHist + kChunk, 0.f);
  _im = _re;
  _sr.assign(kTipHist + kChunk + 1, 0.);
  _si = _sr;
}

// Votes for the level of the sync tip: every place where 4 us have one level and the 1 us before them and after them
// another, the same on both sides, 0.6 to 2.2 MHz up. (The picture has few such places, and at any level; the hsyncs
// are 15 000 a second.) The levels are means over the circle, so that noise and the cut do not matter.
void Folded::find_tip(int m) {
  const int n = kTipHist + m;
  for (int i = 0; i < n; i++) {
    _sr[i + 1] = _sr[i] + _re[i];
    _si[i + 1] = _si[i] + _im[i];
  }
  const auto mean = [&](int a, int b) {
    return std::complex<float>(static_cast<float>(_sr[b] - _sr[a]), static_cast<float>(_si[b] - _si[a])) / static_cast<float>(b - a);
  };
  constexpr int kTip = 19, kSide = 5, kGap = 2;  // 3.8 us, 1 us, 0.4 us (the edges)
  constexpr int kAll = 2 * (kSide + kGap + 1) + kTip;
  for (int i = 0; i < m; i++) _seen[(_n + kAll - kTipHist + i) & (kRing - 1)] = 0;
  for (int i = 0; i + kAll <= n && i < m; i++) {
    const std::complex<float> f = mean(i, i + kSide), t = mean(i + kSide + kGap + 1, i + kSide + kGap + 1 + kTip);
    if (std::norm(t) < 0.5f || std::norm(f) < 0.35f) continue;
    const std::complex<float> b = mean(i + kAll - kSide, i + kAll);
    const std::complex<float> uf = f * std::conj(t), ub = b * std::conj(t);
    const float af = turns_of(uf.imag(), uf.real()) * kTurn, ab = turns_of(ub.imag(), ub.real()) * kTurn;
    if (af < 0.6f || af > 2.2f || std::fabs(af - ab) > 0.5f) continue;
    float at = turns_of(t.imag(), t.real());
    at -= std::floor(at);
    _depths += 0.5f * (af + ab);
    _depth_n++;
    _votes[std::min(kBins - 1, static_cast<int>(at * kBins))] += 1.f;
    // (its middle in _seen; the places next to it are the same pulse's)
    const int64_t at_n = _n - kTipHist + i + kSide + kGap + 1 + kTip / 2;
    _seen[at_n & (kRing - 1)] = 1;
    const float off = at * kTurn - (_cut + kUnder);
    if (!_tip_known || std::fabs(off - kTurn * std::round(off / kTurn)) > 0.4f) continue;
    const auto support = [&](double period) {
      int s = 0;
      for (int k = 1; k <= kLines; k++) {
        const int64_t p = at_n - std::llround(k * period);
        for (int o = -3; o <= 3; o++)
          if (_seen[(p + o) & (kRing - 1)]) {
            s++;
            break;
          }
      }
      return s;
    };
    const int a = support(5 * 63.5555556), c = support(5 * 64.0);
    if (a > c + 8) _ntsc++;
    if (c > a + 8) _pal++;
    if ((_pal > _ntsc ? c : a) < kLines / 2) continue;
    std::fill_n(_hs.begin() + (i + kSide + kGap - 1 - kTipHist + 2 * kLate), kTip + 4, uint8_t{1});
  }
  // The broad pulses of the vertical sync, 27 us of the tip's level and 4.7 us of the blanking's: theirs too
  for (int i = 16; _tip_known && i < m + 16 && i + 150 <= n; i += 2) {
    const auto up = [&](int a, int b) {  // the level over the tip; far off where there is none
      const std::complex<float> v = mean(a, b);
      if (std::norm(v) < 0.3f) return 9.f;
      const float d = turns_of(v.imag(), v.real()) * kTurn - (_cut + kUnder);
      return d - kTurn * std::round(d / kTurn);
    };
    if (std::fabs(up(i, i + 60)) > 0.2f || std::fabs(up(i + 60, i + 120)) > 0.2f) continue;
    if (const float b = up(i - 16, i - 6); b < 0.6f || b > 2.2f) continue;
    const float g = up(i + 131, i + 149);
    if (g < 0.6f || g > 2.2f) continue;
    std::fill_n(_hs.begin() + (i - 2 - kTipHist + 2 * kLate), 124, uint8_t{1});
  }
  std::memmove(_re.data(), _re.data() + m, kTipHist * sizeof(float));
  std::memmove(_im.data(), _im.data() + m, kTipHist * sizeof(float));
  _voted_over += m;
  if (_voted_over < 100000) return;  // 20 ms
  _voted_over = 0;
  _ntsc -= _ntsc / 8;
  _pal -= _pal / 8;
  const auto near = [&](int b) {
    float s = 0;
    for (int k = -3; k <= 3; k++) s += _votes[(b + k + kBins) % kBins];
    return s;
  };
  int best = 0;
  float all = 0;
  for (int b = 0; b < kBins; b++) {
    all += _votes[b];
    if (near(b) > near(best)) best = b;
  }
  if (near(best) > 150 && near(best) > 0.5f * all) {
    double r = 0, w = 0;
    for (int k = -3; k <= 3; k++) {
      r += k * _votes[(best + k + kBins) % kBins];
      w += _votes[(best + k + kBins) % kBins];
    }
    float c = (best + 0.5f + static_cast<float>(r / w)) * (kTurn / kBins) - kUnder;
    // of its places a turn apart the one nearest the last cut, unless that has gone right off the middle
    c += kTurn * std::round((_cut - c) / kTurn);
    if (c > 0.5f || c < -5.5f) c += kTurn * std::round((-2.65f - c) / kTurn);
    if (std::fabs(c - _cut) > 0.1f) _cut = c;
    _depth += (static_cast<float>(_depths / _depth_n) - _depth) * 0.2f;
    _tip_known = true;
  }
  _depths = 0;
  _depth_n = 0;
  for (float &v : _votes) v *= 0.7f;
}

// Each stretch under `low` (a third of the way down from the blanking to the tip) is a sync pulse
// or white that came round. White, if what is just before or after it is brighter than the blanking; or, between two
// dark places, if it has no sync pulse's length (2.3, 4.7 and 27 us). A stretch under 0.8 us between dark places is
// noise and stays, and so does one right at the tip's level: a broad pulse that noise has cut up. in: m samples; out: as many, kLate behind.
void Folded::over_white(const float *in, int m, float *out) {
  float *w = _w.data();
  std::memcpy(w + 2 * kLate, in, m * sizeof(float));
  const float tip = _cut + kUnder, low = tip + 0.7f * _depth, bright = tip + 1.7f * _depth;
  const int n = 2 * kLate + m;
  // What starts before n - kLate is settled now: what comes after such a stretch is here
  int i = _next;
  if (!_tip_known) i = n - kLate;
  while (i < n - kLate) {
    if (w[i] >= low) {
      i++;
      continue;
    }
    int e = i + 1, hs = _hs[i];
    for (;;) {  // (noise lifts a sample or two of a pulse)
      while (e < n && w[e] < low) hs += _hs[e++];
      if (e + 2 < n && w[e] < bright && (w[e + 1] < low || (w[e + 1] < bright && w[e + 2] < low))) e++;
      else break;
    }
    const int len = e - i, na = std::min(4, n - e);
    float before = 0, after = 0, mean = 0;
    for (int k = 1; k <= 4; k++) before += w[i - k] * 0.25f;
    for (int k = 0; k < na; k++) after += w[e + k] / static_cast<float>(na);
    for (int k = i; k < e; k++) mean += w[k] / static_cast<float>(len);
    const bool sync = 2 * hs > len || (len >= 8 && len <= 15) || (len >= 20 && len <= 28) || (len >= 110 && len <= 155);
    // a broad pulse in pieces: at the tip's level, with more of it close by
    int more = 0;
    for (int k = 1; k <= 12; k++) more += (w[i - k] < low) + (e + k < n && w[e + k] < low);
    const bool piece = std::fabs(mean - tip) < 0.12f * _depth && (more > 2 || len > 110 || len < 28);
    const bool beside = before > bright || (na && after > bright);
    if (hs < 8 && (beside || (!sync && len >= 5 && mean < low - 0.05f * _depth && !piece)))
      for (int k = i; k < e; k++)
        if (w[k] < low) w[k] += kTurn;
    i = e;
  }
  _next = i - m;
  // an hsync's own samples that a click of the noise has thrown out of it
  for (int k = kLate; k < kLate + m && _tip_known; k++)
    if (_hs[k - 4] && _hs[k] && _hs[k + 4] && std::fabs(w[k] - tip) > 0.4f * _depth) w[k] = tip;
  // (no sync yet: nothing to be told apart, and a decoder that acquired on it would have the wrong thing)
  if (_tip_known) std::memcpy(out, w + kLate, m * sizeof(float));
  else std::fill(out, out + m, 0.f);
  std::memmove(w, w + m, 2 * kLate * sizeof(float));
  std::memmove(_hs.data(), _hs.data() + m, 2 * kLate);
  std::fill(_hs.begin() + 2 * kLate, _hs.end(), uint8_t{0});
}

void Folded::run(const std::complex<float> *xs, size_t n, float *out) {
  const bool colour = _colour.load(std::memory_order_relaxed);
  while (n > 0) {
    const int m = static_cast<int>(std::min<size_t>(n, kChunk));
    // the adapter's own DC, which does not move: a mean over tenths of a second, so that a still, even picture
    // (a carrier that rests at the middle for a while) is not taken for it
    float sr = 0, si = 0;
    for (int i = 0; i < m; i++) sr += xs[i].real(), si += xs[i].imag();
    const std::complex<float> s(sr / m, si / m);
    _dc = _dc_known ? _dc + (s - _dc) * (0.02f * m / kChunk) : s;
    _dc_known = true;
    float *t = _turn.data(), *re = _re.data() + kTipHist, *im = _im.data() + kTipHist;
    const float dr = _dc.real(), di = _dc.imag();
    {
      const auto one = [&](int i, float pr, float pi) {
        const float r = xs[i].real() - dr, q = xs[i].imag() - di;
        re[i] = r * pr + q * pi;
        im[i] = q * pr - r * pi;
      };
      one(0, _prev.real() - dr, _prev.imag() - di);
      for (int i = 1; i < m; i++) one(i, xs[i - 1].real() - dr, xs[i - 1].imag() - di);
      _prev = xs[m - 1];
    }
    for (int i = 0; i < m; i++) {
      const float g = 1 / std::sqrt(re[i] * re[i] + im[i] * im[i] + 1e-12f);
      re[i] *= g;
      im[i] *= g;
      t[i] = turns_of(im[i], re[i]) * kTurn;
    }
    find_tip(m);
    // (the tip's place is of the turns as they come: so is the cut here, and the shift comes off after)
    float *d = _d.data() + kNotch - 1;
    const float cut = _cut;
    for (int i = 0; i < m; i++) d[i] = t[i] - kTurn * std::floor((t[i] - cut) * (1 / kTurn));
    std::memcpy(t, d, m * sizeof(float));
    over_white(t, m, d);
    for (int i = 0; i < m; i++) d[i] -= _shift;

    float *y = _y.data() + kInterp - 1, *cr = _cr.data() + kInterp - 1, *ci = _ci.data() + kInterp - 1;
    if (colour) {
      // the colour's band brought down to 0, and what is left without it
      for (int i = 0, k = _sub; i < m; i++) {
        const float *w = d + i - (kNotch - 1);
        const float r = dot(w, _bc.data(), kNotch), q = dot(w, _bs.data(), kNotch);
        y[i] = w[kNotch / 2] - 2 * r;
        cr[i] = r * _down_c[k] - q * _down_s[k];
        ci[i] = r * _down_s[k] + q * _down_c[k];
        if (++k == kSubSamples) k = 0;
      }
    } else {
      std::memcpy(y, d - kNotch / 2, m * sizeof(float));
      std::fill(cr, cr + m, 0.f);
      std::fill(ci, ci + m, 0.f);
    }
    for (int u = 0; u < kUp; u++) {
      const float *h = _up[u].data(), *g = _flat[u].data();
      for (int i = 0; i < m; i++) out[kUp * i + u] = dot(y + i - (kInterp - 1), h, kInterp);
      if (!colour) continue;
      for (int i = 0, k = kUp * _sub + u; i < m; i++) {
        out[kUp * i + u] += dot(cr + i - (kInterp - 1), g, kInterp) * _back_c[k] +
                            dot(ci + i - (kInterp - 1), g, kInterp) * _back_s[k];
        if ((k += kUp) >= kSubSamples * kUp) k -= kSubSamples * kUp;
      }
    }
    _sub = (_sub + m) % kSubSamples;
    _n += m;
    std::memmove(_d.data(), _d.data() + m, (kNotch - 1) * sizeof(float));
    for (auto *v : {&_y, &_cr, &_ci}) std::memmove(v->data(), v->data() + m, (kInterp - 1) * sizeof(float));
    out += kUp * m;
    xs += m;
    n -= static_cast<size_t>(m);
  }
}

}  // namespace kp
