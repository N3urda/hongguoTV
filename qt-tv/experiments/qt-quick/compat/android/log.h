#pragma once
// The shared STFT implementation logs one constructor message through Android.
// Host builds need no Android runtime; inference and PCM math are unchanged.
#define ANDROID_LOG_INFO 4
inline int __android_log_print(int, const char *, const char *, ...) { return 0; }
