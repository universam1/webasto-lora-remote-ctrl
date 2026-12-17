#pragma once
// Connection parameters of one BLE link and when to use which set (docs/ble.md, "Connection parameters"). Pure logic,
// no NimBLE: the owner task feeds step() once per tick and sends the request the logic asks for.
//
//  Normal: 30 to 50 ms. Set at connect and after every command, so the app answers quickly.
//  Idle:   400 to 500 ms. A link that is authenticated and has seen no command and no transfer for kConnIdleAfterMs.
//  Bulk:   7.5 to 15 ms. A bulk or firmware transfer that the link opened. Back to Normal (not Idle) when it ends.
#include <stdint.h>

namespace ble {

struct ConnParams {
  uint16_t minInterval;  // units of 1.25 ms
  uint16_t maxInterval;
  uint16_t latency;      // connection events
  uint16_t timeout;      // units of 10 ms
};

constexpr ConnParams kConnNormal = {24, 40, 0, 400};   // 30 to 50 ms, 4 s
constexpr ConnParams kConnIdle = {320, 400, 0, 600};   // 400 to 500 ms, 6 s
constexpr ConnParams kConnBulk = {6, 12, 0, 500};      // 7.5 to 15 ms, 5 s
constexpr uint32_t kConnIdleAfterMs = 15000;
// Wait before a request is repeated after the stack failed it or the link kept the wrong interval: 1 s, doubling to 8 s.
constexpr uint32_t kConnRetryMinMs = 1000;
constexpr uint32_t kConnRetryMaxMs = 8000;

enum class ConnMode : uint8_t { Normal, Idle, Bulk };

// What the stack answered to a request. Busy: an update still runs. Gone: the link no longer exists.
enum class ConnResult : uint8_t { Ok, Busy, Gone, Failed };

inline const ConnParams& connParams(ConnMode m) {
  return m == ConnMode::Idle ? kConnIdle : m == ConnMode::Bulk ? kConnBulk : kConnNormal;
}

class ConnIdle {
 public:
  // New connection: Normal was requested at connect.
  void begin(uint32_t now) {
    want_ = have_ = ConnMode::Normal;
    applied_ = true;
    waiting_ = false;
    retryMs_ = 0;
    last_ = now;
  }

  // A command was written on this link: leave Idle at once.
  void activity(uint32_t now) {
    last_ = now;
    if (want_ == ConnMode::Idle) setWant(ConnMode::Normal);
  }

  // Once per tick. idleAllowed: authenticated, and the role steps down at all. bulk: this link owns an open transfer.
  // busy: a download to this link runs (history, trips), which counts as activity. True while the set returned by
  // mode() is not applied yet: the caller sends it and reports the answer with result(). A request that fails is
  // repeated after a back-off, one that finds an update still running on the next tick.
  bool step(uint32_t now, bool idleAllowed, bool bulk, bool busy) {
    if (bulk) {
      setWant(ConnMode::Bulk);
      last_ = now;
    } else {
      if (want_ == ConnMode::Bulk) {  // transfer over: Normal, the idle time counts from here
        setWant(ConnMode::Normal);
        last_ = now;
      }
      if (busy || !idleAllowed) activity(now);
      // Signed: the caller may pass a `now` read just before the activity.
      else if (want_ == ConnMode::Normal && (int32_t)(now - last_) >= (int32_t)kConnIdleAfterMs) setWant(ConnMode::Idle);
    }
    if (applied_ && want_ == have_) return false;
    return !waiting_ || (int32_t)(now - retryAt_) >= 0;
  }

  // The answer to the request step() asked for. Only Ok counts the set as applied.
  void result(uint32_t now, ConnResult r) {
    switch (r) {
      case ConnResult::Ok: requested(); break;
      case ConnResult::Busy: break;
      case ConnResult::Gone:  // the link is closing and its slot is reset next: nothing left to ask
        have_ = want_;
        applied_ = true;
        waiting_ = false;
        break;
      case ConnResult::Failed: failed(now); break;
    }
  }

  // The stack reported the interval of this link after an update (units of 1.25 ms, 0 = none). It carries no status,
  // but a failed or refused update leaves the old interval. Normal wanted and applied, yet the link stays above
  // the Normal range: the request did not take, ask again after a back-off.
  void updated(uint32_t now, uint16_t interval) {
    if (interval == 0) return;
    if (want_ == ConnMode::Normal && have_ == ConnMode::Normal && applied_ && interval > kConnNormal.maxInterval) {
      applied_ = false;
      failed(now);
    } else if (interval <= kConnNormal.maxInterval) {
      retryMs_ = 0;
    }
  }

  ConnMode mode() const { return want_; }
  void requested() {
    have_ = want_;
    applied_ = true;
    waiting_ = false;
  }

 private:
  void setWant(ConnMode m) {
    if (m == want_) return;
    want_ = m;
    waiting_ = false;  // a new wish is not held back by the back-off of the old one
    retryMs_ = 0;
  }
  void failed(uint32_t now) {
    retryMs_ = retryMs_ == 0 ? kConnRetryMinMs : retryMs_ >= kConnRetryMaxMs / 2 ? kConnRetryMaxMs : retryMs_ * 2;
    retryAt_ = now + retryMs_;
    waiting_ = true;
  }

  ConnMode want_ = ConnMode::Normal;  // what the link should have
  ConnMode have_ = ConnMode::Normal;  // what the stack accepted last
  bool applied_ = true;               // false: have_ is not what the link has (the central kept the old interval)
  bool waiting_ = false;              // back-off running until retryAt_
  uint32_t retryMs_ = 0;
  uint32_t retryAt_ = 0;
  uint32_t last_ = 0;
};

}  // namespace ble
