#pragma once
#include <cstddef>
#include <cstdint>

namespace lab_audio {
void set_device(int id);
bool shared_mix();
void monitor(std::int16_t* output, std::size_t frames) noexcept;
void copy(unsigned lane, const std::int16_t* samples, std::size_t frames) noexcept;
}
