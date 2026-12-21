// fpvDROID front end: the discriminator of a 5 MS/s stream, which is what an RTL8812BU can send over USB 2 (radio.cpp
// kUsb2Rate). The chip picks its samples out of a 20 MHz channel with no filter in between, so the FM signal, up to
// 9 MHz wide, lies folded over itself. Its phase is right at every sample all the same, and the turn from one sample
// to the next is the mean of the frequency between them, less whole turns: the picture averaged over 200 ns, in MHz
// modulo 5. A transmitter whose sync tip and white are less than 5 MHz apart is told apart whole.
//
//  - The circle of 5 MHz is cut open just under the sync tip, so that white has all the room there is. The tip is
//    found by its shape: 4.7 us of one level with the same higher level on both sides (find_tip).
//  - White past the cut (a transmitter with more swing than 5 MHz, or a bright colour) comes round to below the sync
//    tip. A stretch down there that is no sync pulse, by what is beside it and by its length, is taken for the white
//    it is (over_white), up to about 6 MHz over the tip.
//  - NTSC's colour, 3.58 MHz, comes out folded to 1.42 MHz and at a third of its size. Left there it is a pattern of
//    dots over the picture. With colour on it is taken out of the brightness, put back at 3.58 MHz at its own size,
//    and is decoded as any other. PAL's folds to 0.57 MHz at an eighth of its size, into the middle of the brightness:
//    too faint to be had back, the picture is grey.
//  - Out at 20 MS/s, what the decoder is made for, the averaging's loss of fine detail made up for.
//
// The noise of all 20 MHz is folded into the 5, so a weak signal breaks up sooner than at 20 MS/s.
#pragma once
#include <array>
#include <atomic>
#include <complex>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace kp {

class Folded {
public:
  static constexpr double kFsIn = 5e6;
  static constexpr int kUp = 4;  // 20 MS/s out

  Folded(double shift_hz, bool colour);
  // n samples in, kUp * n of discriminator output (MHz)
  void run(const std::complex<float> *x, size_t n, float *out);
  // NTSC's colour is put back (decode()'s side says which standard it is)
  void set_colour(bool on) { _colour.store(on, std::memory_order_relaxed); }
  float cut() const { return _cut; }

private:
  static constexpr int kNotch = 41;    // taps of the colour's band-pass
  static constexpr int kInterp = 16;   // taps a phase of the interpolator
  static constexpr int kChunk = 4096;
  static constexpr float kTurn = 5.f;  // MHz
  static constexpr int kBins = 100;    // of 0.05 MHz
  static constexpr int kSubTurns = 63, kSubSamples = 88;  // NTSC's subcarrier: 63 turns in 88 samples, exactly
  static constexpr int kLate = 176;    // samples over_white is behind: longer than a broad pulse (27 us)
  static constexpr int kTipHist = 168;  // samples find_tip looks back over a chunk's start

public:
  // The outputs after an input's own that it still reaches (FrontEnd::reached)
  static constexpr int kReach = kUp * (kLate + kNotch + kInterp + 2);

private:
  void find_tip(int m);
  void over_white(const float *in, int m, float *out);

  float _shift;  // MHz
  std::atomic<bool> _colour;
  std::complex<float> _prev{1, 0}, _dc{};
  bool _dc_known = false;
  static constexpr float kUnder = 0.35f;  // the cut lies so far under the tip (MHz)
  float _cut = -2.65f;
  float _depth = 1.3f;    // the sync's (MHz)
  double _depths = 0;     // of this stretch's votes, summed, and how many
  int _depth_n = 0;
  // over_white's: 2 kLate samples of before, then the chunk; those find_tip has an hsync on; where it goes on
  std::vector<float> _w;
  std::vector<uint8_t> _hs;
  int _next = kLate;
  // where the last kLines lines had something of an hsync's shape (a ring, by the sample): an hsync has one a line
  // back, two lines back and so on, a thing in the picture has not for long
  static constexpr int kRing = 1 << 15, kLines = 64;
  std::vector<uint8_t> _seen;
  int64_t _n = 0;         // samples so far, at the next chunk's start
  int _ntsc = 0, _pal = 0;  // support found at either line period, lately
  bool _tip_known = false;
  // the turns as points on the circle, for find_tip, their sums; and its votes
  std::vector<float> _re, _im;
  std::vector<double> _sr, _si;
  std::array<float, kBins> _votes{};
  int _voted_over = 0;
  std::vector<float> _turn, _d, _y, _cr, _ci;  // (_d, _y, _cr, _ci: with their filters' history in front)
  std::array<float, kNotch> _bc, _bs;          // the colour's band, about the middle tap
  std::array<std::array<float, kInterp>, kUp> _up, _flat;  // the brightness's interpolator, the colour's
  std::array<float, kSubSamples> _down_c, _down_s;
  std::array<float, kSubSamples * kUp> _back_c, _back_s;
  int _sub = 0;  // the next chunk's first sample in the subcarrier's 88
};

}  // namespace kp
