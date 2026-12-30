#pragma once

#include <cstdint>
#include <optional>
#include <type_traits>

// Presentation only. Stored in the unused tail of Info::reservedS on a
// managed stream shell, NOT in its poll origin or capacity/wear fields.
// A versioned tag distinguishes this record from older zero-filled shells.
struct ManagedPresentationLifecycle {
  static constexpr uint32_t version = 0x4D4C0100u;
  static constexpr uint32_t maximumLifetimeSec = 60u * 24u * 3600u;
  uint32_t tag;
  uint32_t startSec;
  uint32_t officialEndSec;
  uint32_t expectedEndSec;

  unsigned family() const { return tag & 0xFFu; }
  bool valid() const {
    return (tag & 0xFFFFFF00u) == version && family() > 0 && family() <= 15 &&
        startSec > 0 && (officialEndSec || expectedEndSec) &&
        (!officialEndSec || (officialEndSec > startSec && officialEndSec - startSec <= maximumLifetimeSec)) &&
        (!expectedEndSec || (expectedEndSec > startSec && expectedEndSec - startSec <= maximumLifetimeSec));
  }
  // Extension of an otherwise-expired Clone/active roster only. Dates alone
  // never preserve a stale record, nor revive a manually removed/finished one.
  bool holdsRoster(uint32_t now, uint32_t terminal, bool inactive, uint32_t maxAgeSec) const {
    constexpr uint32_t futureSkewSec = 15u;
    if (inactive || !valid()) return false;
    const uint32_t end = expectedEndSec ? expectedEndSec : officialEndSec;
    if (now < startSec || now > end ||
        terminal < startSec || terminal > end) return false;
    return uint64_t(terminal) <= uint64_t(now) + futureSkewSec &&
        uint64_t(now) <= uint64_t(terminal) + maxAgeSec;
  }
  static std::optional<ManagedPresentationLifecycle> fromMillis(
      unsigned family, int64_t startMs, int64_t officialEndMs, int64_t expectedEndMs) {
    constexpr int64_t maxMs = int64_t(UINT32_MAX) * 1000 + 999;
    if (!family || family > 15 || startMs < 1000 || startMs > maxMs ||
        officialEndMs < 0 || officialEndMs > maxMs ||
        expectedEndMs < 0 || expectedEndMs > maxMs) return std::nullopt;
    ManagedPresentationLifecycle result{version | family,
        static_cast<uint32_t>(startMs / 1000),
        static_cast<uint32_t>(officialEndMs / 1000),
        static_cast<uint32_t>(expectedEndMs / 1000)};
    if ((officialEndMs && !result.officialEndSec) ||
        (expectedEndMs && !result.expectedEndSec) || !result.valid()) return std::nullopt;
    return result;
  }
};
static_assert(sizeof(ManagedPresentationLifecycle) == 16);
static_assert(std::is_trivially_copyable_v<ManagedPresentationLifecycle>);
