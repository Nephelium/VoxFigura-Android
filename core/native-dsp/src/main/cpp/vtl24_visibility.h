#pragma once

#if !defined(_WIN32) && !defined(__declspec)
#define __declspec(x) __attribute__((visibility("default")))
#endif
