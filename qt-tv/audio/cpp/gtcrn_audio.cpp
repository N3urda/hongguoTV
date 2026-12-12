#include "gtcrn_audio.h"
#include "third_party/gtcrn/gtcrn.h"
#include "third_party/gtcrn/stft.h"
#include <algorithm>
#include <array>
#include <numeric>
#include <chrono>
#include <cmath>
#include <stdexcept>

namespace {
constexpr int H = 256, T = 16;
constexpr double PI = 3.141592653589793;
// Causal, windowed-sinc interpolation. Fixed-size history; no whole-file
// buffering.
struct Resampler {
  std::vector<float> history = std::vector<float>(2 * T + 2, 0);
  double cutoff;
  std::vector<std::array<double, 2 * T>> kernels;
  std::vector<double> norms;
  double coefficient(double d) const {
    const double v = 2 * cutoff * d;
    const double sinc = std::abs(v) < 1e-10 ? 1 : std::sin(PI * v) / (PI * v);
    return 2 * cutoff * sinc * (.5 + .5 * std::cos(PI * d / T));
  }
  explicit Resampler(double cut, int phases) : cutoff(cut) {
    // Common audio rates need only 1..441 phases. Bound memory for unusual
    // coprime rates, retaining the exact original kernel as their fallback.
    if (phases > 1024) return;
    kernels.resize(phases);
    norms.resize(phases, 0);
    for (int phase = 0; phase < phases; phase++) {
      for (int tap = 0; tap < 2 * T; tap++) {
        const double k = coefficient(double(phase) / phases - (-T + 1 + tap));
        kernels[phase][tap] = k;
        norms[phase] += k;
      }
    }
  }
  float at(const std::vector<float> &in, int i) const {
    if (i >= 0)
      return i < int(in.size()) ? in[i] : 0;
    int j = int(history.size()) + i;
    return j >= 0 ? history[j] : 0;
  }
  float sample(const std::vector<float> &in, double position) const {
    int center = int(std::floor(position));
    if (!kernels.empty()) {
      const double fractional = position - center;
      const int phase = int(std::lround(fractional * kernels.size()));
      // A large running timestamp may round an integer to the previous cell.
      // Only use the cached rational phase when it matches the requested one.
      if (std::abs(fractional - double(phase) / kernels.size()) < 1e-7) {
        if (phase == int(kernels.size())) center++;
        const auto index = phase % kernels.size();
        double sum = 0;
        for (int tap = 0; tap < 2 * T; tap++)
          sum += at(in, center - T + 1 + tap) * kernels[index][tap];
        return norms[index] > 1e-8 ? float(sum / norms[index]) : 0;
      }
    }
    double sum = 0, norm = 0;
    for (int i = center - T + 1; i <= center + T; i++) {
      const double k = coefficient(position - i);
      sum += at(in, i) * k;
      norm += k;
    }
    return norm > 1e-8 ? float(sum / norm) : 0;
  }
  void remember(const std::vector<float> &in) {
    if (in.size() >= history.size())
      std::copy(in.end() - history.size(), in.end(), history.begin());
    else {
      std::rotate(history.begin(), history.begin() + in.size(), history.end());
      std::copy(in.begin(), in.end(), history.end() - in.size());
    }
  }
  void reset() { std::fill(history.begin(), history.end(), 0); }
};
} // namespace
struct GtcrnAudio::Impl {
  Gtcrn *model;
  poise::STFTProcessor stft;
  int rate, channels, delay, target = 0;
  double blend = 0;
  uint64_t input = 0, emitted = 0, index = 0, start = 0;
  int skip;
  bool ended = false;
  std::vector<int16_t> pending, dry;
  size_t dryPos = 0;
  Resampler down, up;
  Impl(const void *w, size_t n, int r, int c)
      : model(gtcrn_create(w, n)), rate(r), channels(c),
        delay(int(std::round(T + (H + T) * r / 16000.))), skip(delay),
        dry(delay * c, 0),
        down(.475 * std::min(1., 16000. / r), 16000 / std::gcd(r, 16000)),
        up(.475, r / std::gcd(r, 16000)) {
    if (!model || r < 16000 || r > 192000 || c < 1 || c > 8) {
      if (model)
        gtcrn_destroy(model);
      throw std::runtime_error("Unsupported GTCRN model or PCM format");
    }
  }
  ~Impl() { gtcrn_destroy(model); }
  void reset() {
    gtcrn_reset(model);
    stft.reset();
    down.reset();
    up.reset();
    pending.clear();
    std::fill(dry.begin(), dry.end(), 0);
    dryPos = 0;
    input = emitted = index = start = 0;
    skip = delay;
    blend = 0;
    ended = false;
  }
};
GtcrnAudio::GtcrnAudio(const void *w, size_t b, int r, int c) {
  if (r < 16000 || r > 192000 || c < 1 || c > 8)
    throw std::invalid_argument("Unsupported PCM format");
  impl = std::make_unique<Impl>(w, b, r, c);
}
GtcrnAudio::~GtcrnAudio() = default;
void GtcrnAudio::reset() {
  impl->reset();
  blocks = 0;
  processingMs = 0;
}
void GtcrnAudio::setMix(int p) {
  if (p < 0 || p > 100 || p % 20)
    throw std::invalid_argument("Mix must be 0,20,40,60,80,100");
  impl->target = p;
}
std::vector<int16_t> GtcrnAudio::push(const int16_t *pcm, size_t frames,
                                      bool end) {
  auto &a = *impl;
  if (a.ended) {
    if (frames)
      throw std::logic_error("PCM input after EOS requires reset");
    return {};
  }
  if (end)
    a.ended = true;
  auto begun = std::chrono::steady_clock::now();
  a.input += frames;
  if (frames)
    a.pending.insert(a.pending.end(), pcm, pcm + frames * a.channels);
  if (end)
    a.pending.insert(
        a.pending.end(),
        size_t(a.delay + 3 * std::ceil(H * a.rate / 16000.)) * a.channels, 0);
  std::vector<int16_t> output;
  output.reserve((frames + a.rate / 20) * a.channels);
  while (true) {
    uint64_t next = (a.index + 1) * H * uint64_t(a.rate) / 16000;
    size_t count = next - a.start;
    if (a.pending.size() < count * a.channels)
      break;
    std::vector<float> mono(count), wet(count, 0);
    bool infer = a.target > 0 || a.blend > 0;
    if (infer) {
      for (size_t i = 0; i < count; i++) {
        double v = 0;
        for (int c = 0; c < a.channels; c++)
          v += a.pending[i * a.channels + c] / 32768.;
        mono[i] = float(v / a.channels);
      }
      float chunk[H], real[257], imag[257], mix[514], enh[514], enhReal[257],
          enhImag[257], enhanced[H];
      for (int j = 0; j < H; j++)
        chunk[j] = a.down.sample(mono, (a.index * H + j) * a.rate / 16000. -
                                           a.start - T);
      a.down.remember(mono);
      a.stft.computeSTFT(chunk, real, imag);
      for (int j = 0; j < 257; j++) {
        mix[2 * j] = real[j];
        mix[2 * j + 1] = imag[j];
      }
      gtcrn_run(a.model, mix, enh);
      for (int j = 0; j < 257; j++) {
        enhReal[j] = enh[2 * j];
        enhImag[j] = enh[2 * j + 1];
      }
      a.stft.reconstructAudio(enhReal, enhImag, enhanced);
      std::vector<float> modelOut(enhanced, enhanced + H);
      for (size_t i = 0; i < count; i++)
        wet[i] = a.up.sample(modelOut,
                             (a.start + i) * 16000. / a.rate - a.index * H - T);
      a.up.remember(modelOut);
      blocks++;
    }
    double goal = a.target / 100., step = 1. / (a.rate * .080);
    for (size_t i = 0; i < count; i++) {
      a.blend += std::clamp(goal - a.blend, -step, step);
      bool take = a.skip == 0 && a.emitted < a.input;
      for (int c = 0; c < a.channels; c++) {
        int16_t old = a.dry[a.dryPos];
        a.dry[a.dryPos] = a.pending[i * a.channels + c];
        a.dryPos = (a.dryPos + 1) % a.dry.size();
        if (take) {
          double enhanced = std::isfinite(wet[i]) ? wet[i] : old / 32768.;
          double v = (1 - a.blend) * old + a.blend * enhanced * 32768.;
          output.push_back(
              int16_t(std::clamp(std::lround(v), -32768L, 32767L)));
        }
      }
      if (a.skip > 0)
        a.skip--;
      else if (take)
        a.emitted++;
    }
    if (infer && a.blend == 0) {
      gtcrn_reset(a.model);
      a.stft.reset();
      a.down.reset();
      a.up.reset();
    }
    a.pending.erase(a.pending.begin(), a.pending.begin() + count * a.channels);
    a.start = next;
    a.index++;
    if (end && a.emitted == a.input) {
      a.pending.clear();
      break;
    }
  }
  processingMs += std::chrono::duration<double, std::milli>(
                      std::chrono::steady_clock::now() - begun)
                      .count();
  return output;
}
