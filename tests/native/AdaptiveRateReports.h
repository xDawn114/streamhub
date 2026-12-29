#pragma once

#include <cstdint>
#include <string>
#include <string_view>

namespace rate_test {
  constexpr std::string_view ping {"\4\0\0\0\0\0\0\0", 8};

  inline std::string gap(std::uint32_t first, std::uint32_t after) {
    std::string wire(8, '\0');
    for (int i = 0; i < 4; ++i) {
      wire[i] = char(first >> (24 - i * 8));
      wire[i + 4] = char(after >> (24 - i * 8));
    }
    return wire;
  }

  // The payload after the encrypted control header, matching reportFinalFrameFecStatus().
  inline std::string report(std::uint32_t frame, bool recovered = false, int block = 0) {
    std::string wire(21, '\0');
    for (int i = 0; i < 4; ++i) wire[i] = char(frame >> (24 - i * 8));
    wire[5] = recovered ? 11 : 10; wire[7] = 8; wire[9] = 2;
    wire[11] = 10; wire[13] = 2;
    wire[15] = 8; wire[17] = recovered ? 2 : 1;
    wire[18] = 20; wire[19] = char(block); wire[20] = 2;
    return wire;
  }
}  // namespace rate_test
