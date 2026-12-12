#pragma once
#include <cstdint>
#include <memory>
#include <vector>
class GtcrnAudio {
public:
  GtcrnAudio(const void *weights, size_t bytes, int rate, int channels);
  ~GtcrnAudio();
  void reset();
  void setMix(int percent);
  std::vector<int16_t> push(const int16_t *pcm, size_t frames,
                            bool end = false);
  uint64_t blocks = 0;
  double processingMs = 0;

private:
  struct Impl;
  std::unique_ptr<Impl> impl;
};
