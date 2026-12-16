#include <unity.h>
#include <stdio.h>
#include <string.h>
#include <vector>
#include "../../lib/webasto_core/ota_xfer.h"
#include "tinfl/tinfl.h"
#include "zlib_vector.h"

using namespace wh::ota;

void setUp() {}
void tearDown() {}

static const uint8_t kOk = (uint8_t)wh::CmdResult::Ok;
static const uint8_t kBad = (uint8_t)wh::CmdResult::Unsupported;

static std::vector<uint8_t> startArgs(uint8_t role, uint8_t flags, uint32_t wire, uint32_t image, uint16_t window) {
  std::vector<uint8_t> a(kStartArgsLen, 0);
  a[0] = role;
  a[1] = flags;
  wh::bulk::wr32(&a[2], wire);
  wh::bulk::wr32(&a[6], image);
  for (size_t i = 0; i < kShaLen; ++i) a[10 + i] = (uint8_t)(0xA0 + i);
  a[10 + kShaLen] = (uint8_t)window;
  a[11 + kShaLen] = (uint8_t)(window >> 8);
  return a;
}

static uint8_t parse(const std::vector<uint8_t>& a, uint8_t own, Start& s) { return parseStart(a.data(), a.size(), own, s); }

void test_start_layout_is_44_bytes() {
  TEST_ASSERT_EQUAL_UINT32(44, kStartArgsLen);
  Start s;
  auto a = startArgs(kRoleReceiver, kFlagZlib, 800000, 1600000, 16384);
  TEST_ASSERT_EQUAL_UINT8(kOk, parse(a, kRoleReceiver, s));
  TEST_ASSERT_EQUAL_UINT8(kRoleReceiver, s.role);
  TEST_ASSERT_TRUE(s.zlib());
  TEST_ASSERT_EQUAL_UINT32(800000, s.wireSize);
  TEST_ASSERT_EQUAL_UINT32(1600000, s.imageSize);
  TEST_ASSERT_EQUAL_UINT16(16384, s.window);
  TEST_ASSERT_EQUAL_UINT8(0xA0, s.sha[0]);
  TEST_ASSERT_EQUAL_UINT8(0xBF, s.sha[31]);
}

void test_start_role_must_be_own() {
  Start s;
  TEST_ASSERT_EQUAL_UINT8(kBad, parse(startArgs(kRoleSender, 1, 10, 20, 1000), kRoleReceiver, s));
  TEST_ASSERT_EQUAL_UINT8(kBad, parse(startArgs(kRoleReceiver, 1, 10, 20, 1000), kRoleSender, s));
  TEST_ASSERT_EQUAL_UINT8(kOk, parse(startArgs(kRoleSender, 1, 10, 20, 1000), kRoleSender, s));
  TEST_ASSERT_EQUAL_UINT8(kBad, parse(startArgs(0, 1, 10, 20, 1000), kRoleReceiver, s));
  TEST_ASSERT_EQUAL_UINT8(kBad, parse(startArgs(3, 1, 10, 20, 1000), kRoleSender, s));
}

void test_own_role_mapping() {
  TEST_ASSERT_EQUAL_UINT8(kRoleReceiver, ownRole(ble::RoleReceiver));
  TEST_ASSERT_EQUAL_UINT8(kRoleSender, ownRole(ble::RoleSender));
}

void test_start_flags_and_sizes() {
  Start s;
  TEST_ASSERT_EQUAL_UINT8(kBad, parse(startArgs(1, 0x02, 10, 20, 1000), 1, s));
  TEST_ASSERT_EQUAL_UINT8(kBad, parse(startArgs(1, 0x81, 10, 20, 1000), 1, s));
  TEST_ASSERT_EQUAL_UINT8(kBad, parse(startArgs(1, 1, 0, 20, 1000), 1, s));
  TEST_ASSERT_EQUAL_UINT8(kBad, parse(startArgs(1, 1, 10, 0, 1000), 1, s));
  TEST_ASSERT_EQUAL_UINT8(kBad, parse(startArgs(1, 1, 10, 20, 0), 1, s));
  // raw: wire and image size are the same thing
  TEST_ASSERT_EQUAL_UINT8(kOk, parse(startArgs(1, 0, 20, 20, 1000), 1, s));
  TEST_ASSERT_FALSE(s.zlib());
  TEST_ASSERT_EQUAL_UINT8(kBad, parse(startArgs(1, 0, 10, 20, 1000), 1, s));
  // compressed may be larger than the image for incompressible data
  TEST_ASSERT_EQUAL_UINT8(kOk, parse(startArgs(1, 1, 30, 20, 1000), 1, s));
}

void test_start_length() {
  Start s;
  auto a = startArgs(1, 1, 10, 20, 1000);
  TEST_ASSERT_EQUAL_UINT8(kBad, parseStart(a.data(), a.size() - 1, 1, s));
  a.push_back(0);
  TEST_ASSERT_EQUAL_UINT8(kBad, parse(a, 1, s));
  TEST_ASSERT_EQUAL_UINT8(kBad, parseStart(nullptr, 0, 1, s));
}

void test_start_failure_leaves_output_untouched() {
  Start s;
  s.wireSize = 77;
  TEST_ASSERT_EQUAL_UINT8(kBad, parse(startArgs(2, 1, 10, 20, 1000), 1, s));
  TEST_ASSERT_EQUAL_UINT32(77, s.wireSize);
}

void test_slot_fit() {
  Start s;
  parse(startArgs(1, 1, 10, 0x1B0000, 1000), 1, s);
  TEST_ASSERT_TRUE(fitsSlot(s, 0x1B0000));
  TEST_ASSERT_FALSE(fitsSlot(s, 0x1AFFFF));
}

void test_phase() {
  Phase p;
  TEST_ASSERT_TRUE(p.state() == Phase::S::Idle);
  TEST_ASSERT_FALSE(p.takeFinish());
  p.begin();
  TEST_ASSERT_TRUE(p.state() == Phase::S::Receiving);
  TEST_ASSERT_FALSE(p.takeFinish());  // data still coming
  TEST_ASSERT_FALSE(p.finishTimedOut(1000000));
  p.dataDone(1000);
  TEST_ASSERT_TRUE(p.state() == Phase::S::AwaitFinish);
  TEST_ASSERT_FALSE(p.finishTimedOut(1000 + kFinishTimeoutMs - 1));
  TEST_ASSERT_TRUE(p.finishTimedOut(1000 + kFinishTimeoutMs));
  p.dataDone(999999);  // a second call does not move the deadline
  TEST_ASSERT_TRUE(p.finishTimedOut(1000 + kFinishTimeoutMs));
  TEST_ASSERT_TRUE(p.takeFinish());
  TEST_ASSERT_FALSE(p.takeFinish());  // once
  TEST_ASSERT_TRUE(p.state() == Phase::S::Finishing);
  TEST_ASSERT_FALSE(p.finishTimedOut(1000 + 10 * kFinishTimeoutMs));
}

void test_phase_timeout_wraps() {
  Phase p;
  p.begin();
  p.dataDone(0xFFFFFF00u);
  TEST_ASSERT_FALSE(p.finishTimedOut(0xFFFFFF00u + 1000));
  TEST_ASSERT_TRUE(p.finishTimedOut(0xFFFFFF00u + kFinishTimeoutMs));
}

// Test doubles: the hash keeps every byte, the flash records each write.
struct FakeHash {
  std::vector<uint8_t> bytes;
  void update(const uint8_t* p, size_t n) { bytes.insert(bytes.end(), p, p + n); }
};
struct FakeFlash {
  std::vector<uint8_t> data;
  std::vector<size_t> writes;
  int failAt = -1;  // index of the write that fails
  bool write(const uint8_t* p, size_t n) {
    if ((int)writes.size() == failAt) return false;
    writes.push_back(n);
    data.insert(data.end(), p, p + n);
    return true;
  }
};

static std::vector<uint8_t> content(size_t n, uint32_t seed = 1) {
  std::vector<uint8_t> v(n);
  uint32_t x = seed;
  for (size_t i = 0; i < n; ++i) {
    x = x * 1664525u + 1013904223u;
    v[i] = (uint8_t)(x >> 24);
  }
  return v;
}

void test_pipe_sectors_and_tail() {
  FakeHash h;
  FakeFlash f;
  uint8_t sector[kSector];
  ImagePipe<FakeHash, FakeFlash> p;
  const size_t total = 2 * kSector + 1234;
  p.begin(&h, &f, sector, (uint32_t)total);
  auto d = content(total);
  size_t pos = 0;
  const size_t steps[] = {1, 100, 4000, 7, 5000, 3000};
  for (size_t k = 0; pos < total; ++k) {
    size_t n = steps[k % 6];
    if (n > total - pos) n = total - pos;
    TEST_ASSERT_TRUE(p.push(d.data() + pos, n) == Err::None);
    pos += n;
  }
  TEST_ASSERT_EQUAL_UINT32(total, p.written());
  TEST_ASSERT_EQUAL_UINT32(2, f.writes.size());  // the tail is still buffered
  TEST_ASSERT_TRUE(p.finish() == Err::None);
  TEST_ASSERT_EQUAL_UINT32(3, f.writes.size());
  TEST_ASSERT_EQUAL_UINT32(kSector, f.writes[0]);
  TEST_ASSERT_EQUAL_UINT32(kSector, f.writes[1]);
  TEST_ASSERT_EQUAL_UINT32(1234, f.writes[2]);
  TEST_ASSERT_TRUE(f.data == d);
  TEST_ASSERT_TRUE(h.bytes == d);
}

void test_pipe_exact_sector_multiple_has_no_tail() {
  FakeHash h;
  FakeFlash f;
  uint8_t sector[kSector];
  ImagePipe<FakeHash, FakeFlash> p;
  p.begin(&h, &f, sector, 2 * kSector);
  auto d = content(2 * kSector);
  TEST_ASSERT_TRUE(p.push(d.data(), d.size()) == Err::None);
  TEST_ASSERT_TRUE(p.finish() == Err::None);
  TEST_ASSERT_EQUAL_UINT32(2, f.writes.size());
}

void test_pipe_rejects_more_than_image_size() {
  FakeHash h;
  FakeFlash f;
  uint8_t sector[kSector];
  ImagePipe<FakeHash, FakeFlash> p;
  p.begin(&h, &f, sector, 100);
  auto d = content(101);
  TEST_ASSERT_TRUE(p.push(d.data(), 60) == Err::None);
  TEST_ASSERT_TRUE(p.push(d.data(), 41) == Err::Size);
  TEST_ASSERT_EQUAL_UINT32(60, p.written());
  TEST_ASSERT_EQUAL_UINT32(60, h.bytes.size());  // nothing of the rejected chunk is hashed
}

void test_pipe_short_image_fails_at_finish() {
  FakeHash h;
  FakeFlash f;
  uint8_t sector[kSector];
  ImagePipe<FakeHash, FakeFlash> p;
  p.begin(&h, &f, sector, 100);
  auto d = content(99);
  TEST_ASSERT_TRUE(p.push(d.data(), 99) == Err::None);
  TEST_ASSERT_TRUE(p.finish() == Err::Size);
  TEST_ASSERT_EQUAL_UINT32(0, f.writes.size());
}

void test_pipe_flash_failure() {
  FakeHash h;
  FakeFlash f;
  f.failAt = 1;
  uint8_t sector[kSector];
  ImagePipe<FakeHash, FakeFlash> p;
  p.begin(&h, &f, sector, 3 * kSector);
  auto d = content(3 * kSector);
  TEST_ASSERT_TRUE(p.push(d.data(), kSector) == Err::None);
  TEST_ASSERT_TRUE(p.push(d.data() + kSector, 2 * kSector) == Err::Flash);
  FakeFlash g;
  g.failAt = 0;
  p.begin(&h, &g, sector, 10);
  TEST_ASSERT_TRUE(p.push(d.data(), 10) == Err::None);
  TEST_ASSERT_TRUE(p.finish() == Err::Flash);  // failing tail write
}

// Fake inflate step. Input byte 0xFE ends the stream, 0xFF is a corrupt code, any other byte b produces `rep` bytes
// of value b. maxIn / maxOut cap what one call does (0 = unlimited) so the driver sees partial consumption and
// MoreOutput. Checks that the output span stays inside the dictionary like tinfl requires.
struct FakeStep {
  size_t rep = 1;
  size_t maxIn = 0;
  size_t maxOut = 0;
  bool stuck = false;   // returns NeedInput / MoreOutput without any progress
  bool violation = false;
  size_t pend = 0;
  uint8_t cur = 0;
  bool endSeen = false;
  Step step(const uint8_t* in, size_t* inLen, uint8_t* dict, uint8_t* out, size_t* outLen) {
    if (out < dict || out + *outLen > dict + kDictSize) violation = true;
    if (stuck) {
      *inLen = 0;
      *outLen = 0;
      return Step::MoreOutput;
    }
    size_t inCap = (maxIn && maxIn < *inLen) ? maxIn : *inLen;
    size_t outCap = (maxOut && maxOut < *outLen) ? maxOut : *outLen;
    size_t i = 0, o = 0;
    for (;;) {
      while (pend && o < outCap) {
        out[o++] = cur;
        --pend;
      }
      if (pend) break;
      if (endSeen) break;
      if (i >= inCap) break;
      const uint8_t b = in[i++];
      if (b == 0xFF) {
        *inLen = i;
        *outLen = o;
        return Step::Error;
      }
      if (b == 0xFE) {
        endSeen = true;
        continue;
      }
      cur = b;
      pend = rep;
    }
    *inLen = i;
    *outLen = o;
    if (pend) return Step::MoreOutput;
    if (endSeen) return Step::Done;
    return Step::NeedInput;
  }
};

static std::vector<uint8_t> plain(size_t n) {  // bytes 0..0xFD only
  auto v = content(n, 7);
  for (auto& b : v) b %= 0xFE;
  return v;
}

struct Rig {
  FakeStep step;
  FakeHash h;
  FakeFlash f;
  uint8_t sector[kSector];
  uint8_t dict[kDictSize];
  ImagePipe<FakeHash, FakeFlash> pipe;
  Inflater<FakeStep, ImagePipe<FakeHash, FakeFlash>> inf;
  void begin(uint32_t imageSize) {
    pipe.begin(&h, &f, sector, imageSize);
    inf.begin(&step, &pipe, dict);
  }
};

static Err feedAll(Rig& r, const std::vector<uint8_t>& in, size_t chunk) {
  for (size_t pos = 0; pos < in.size(); pos += chunk) {
    size_t n = in.size() - pos < chunk ? in.size() - pos : chunk;
    Err e = r.inf.feed(in.data() + pos, n);
    if (e != Err::None) return e;
  }
  return Err::None;
}

void test_inflate_identity_in_chunks() {
  static Rig r;
  r = Rig();
  auto d = plain(10000);
  auto in = d;
  in.push_back(0xFE);
  for (size_t chunk : {1u, 7u, 240u, 4096u, 20000u}) {
    r = Rig();
    r.begin((uint32_t)d.size());
    TEST_ASSERT_TRUE(feedAll(r, in, chunk) == Err::None);
    TEST_ASSERT_TRUE(r.inf.done());
    TEST_ASSERT_TRUE(r.inf.finish() == Err::None);
    TEST_ASSERT_TRUE(r.pipe.finish() == Err::None);
    TEST_ASSERT_TRUE(r.f.data == d);
    TEST_ASSERT_TRUE(r.h.bytes == d);
    TEST_ASSERT_FALSE(r.step.violation);
  }
}

void test_inflate_wraps_the_dictionary() {
  static Rig r;
  r = Rig();
  r.begin(100000);
  r.step.rep = 1;
  auto d = plain(100000);
  auto in = d;
  in.push_back(0xFE);
  r.step.maxOut = 5000;  // several MoreOutput rounds per frame
  TEST_ASSERT_TRUE(feedAll(r, in, 240) == Err::None);
  TEST_ASSERT_TRUE(r.pipe.finish() == Err::None);
  TEST_ASSERT_TRUE(r.f.data == d);
  TEST_ASSERT_FALSE(r.step.violation);
}

void test_inflate_expansion_drains_more_output() {
  static Rig r;
  r = Rig();
  r.step.rep = 300;
  r.step.maxOut = 1000;
  r.step.maxIn = 3;
  auto src = plain(500);
  std::vector<uint8_t> expect;
  for (uint8_t b : src) expect.insert(expect.end(), 300, b);
  auto in = src;
  in.push_back(0xFE);
  r.begin((uint32_t)expect.size());
  TEST_ASSERT_TRUE(feedAll(r, in, 240) == Err::None);
  TEST_ASSERT_TRUE(r.pipe.finish() == Err::None);
  TEST_ASSERT_TRUE(r.f.data == expect);
  TEST_ASSERT_FALSE(r.step.violation);
}

void test_inflate_output_above_image_size() {
  static Rig r;
  r = Rig();
  r.begin(100);
  auto in = plain(200);
  in.push_back(0xFE);
  TEST_ASSERT_TRUE(feedAll(r, in, 240) == Err::Size);
}

void test_inflate_short_output_fails_at_pipe_finish() {
  static Rig r;
  r = Rig();
  r.begin(100);
  auto in = plain(50);
  in.push_back(0xFE);
  TEST_ASSERT_TRUE(feedAll(r, in, 240) == Err::None);
  TEST_ASSERT_TRUE(r.inf.finish() == Err::None);
  TEST_ASSERT_TRUE(r.pipe.finish() == Err::Size);
}

void test_inflate_corrupt_stream() {
  static Rig r;
  r = Rig();
  r.begin(1000);
  auto in = plain(10);
  in.push_back(0xFF);
  TEST_ASSERT_TRUE(feedAll(r, in, 240) == Err::Inflate);
  TEST_ASSERT_FALSE(r.inf.done());
}

void test_inflate_incomplete_stream() {
  static Rig r;
  r = Rig();
  r.begin(1000);
  auto in = plain(10);  // no end marker
  TEST_ASSERT_TRUE(feedAll(r, in, 4) == Err::None);
  TEST_ASSERT_TRUE(r.inf.finish() == Err::Incomplete);
}

void test_inflate_trailing_bytes() {
  static Rig r;
  // in the same frame as the end
  r = Rig();
  r.begin(10);
  auto in = plain(10);
  in.push_back(0xFE);
  in.push_back(1);
  TEST_ASSERT_TRUE(feedAll(r, in, 240) == Err::Trailing);
  // in a later frame
  r = Rig();
  r.begin(10);
  auto a = plain(10);
  a.push_back(0xFE);
  TEST_ASSERT_TRUE(r.inf.feed(a.data(), a.size()) == Err::None);
  TEST_ASSERT_TRUE(r.inf.done());
  const uint8_t extra = 1;
  TEST_ASSERT_TRUE(r.inf.feed(&extra, 1) == Err::Trailing);
}

void test_inflate_no_progress_does_not_spin() {
  static Rig r;
  r = Rig();
  r.begin(1000);
  r.step.stuck = true;
  const uint8_t b[3] = {1, 2, 3};
  TEST_ASSERT_TRUE(r.inf.feed(b, 3) == Err::Inflate);
}

void test_error_text_exists() {
  TEST_ASSERT_TRUE(strlen(errText(Err::Inflate)) > 0);
  TEST_ASSERT_TRUE(strlen(errText(Err::Trailing)) > 0);
}

void test_same_build() {
  TEST_ASSERT_TRUE(sameBuild("webasto_receiver", "webasto_receiver"));
  TEST_ASSERT_TRUE(sameBuild("webasto_sender", "webasto_sender"));
  TEST_ASSERT_FALSE(sameBuild("webasto_receiver", "webasto_sender"));
  TEST_ASSERT_FALSE(sameBuild("webasto_sender", "webasto_receiver"));
  TEST_ASSERT_FALSE(sameBuild("webasto_receiver", "webasto_receiver_wbus"));  // CAN receiver image onto a W-BUS receiver
  TEST_ASSERT_FALSE(sameBuild("webasto_receiver_wbus", "webasto_receiver"));
  TEST_ASSERT_FALSE(sameBuild("", ""));
  TEST_ASSERT_FALSE(sameBuild(nullptr, "webasto_receiver"));
  TEST_ASSERT_FALSE(sameBuild("webasto_receiver", nullptr));
  // fixed 32 byte field without a terminator: compared over all 32 bytes
  char a[kProjectNameLen], b[kProjectNameLen];
  memset(a, 'x', sizeof a);
  memset(b, 'x', sizeof b);
  TEST_ASSERT_TRUE(sameBuild(a, b));
  b[31] = 'y';
  TEST_ASSERT_FALSE(sameBuild(a, b));
}

// The real tinfl_decompress (miniz 2.x, tinfl/) behind the same Step shape as the ROM wrapper in
// lib/common/bulk_task.cpp (TinflStep), fed with a Python zlib level 9 stream.
struct RealStep {
  tinfl_decompressor d;
  RealStep() { tinfl_init(&d); }
  Step step(const uint8_t* in, size_t* inLen, uint8_t* dict, uint8_t* out, size_t* outLen) {
    const tinfl_status s = tinfl_decompress(&d, in, inLen, dict, out, outLen, TINFL_FLAG_PARSE_ZLIB_HEADER | TINFL_FLAG_HAS_MORE_INPUT);
    switch (s) {
      case TINFL_STATUS_DONE: return Step::Done;
      case TINFL_STATUS_NEEDS_MORE_INPUT: return Step::NeedInput;
      case TINFL_STATUS_HAS_MORE_OUTPUT: return Step::MoreOutput;
      default: return Step::Error;
    }
  }
};

struct RealRig {
  RealStep step;
  FakeHash h;
  FakeFlash f;
  uint8_t sector[kSector];
  uint8_t dict[kDictSize];
  ImagePipe<FakeHash, FakeFlash> pipe;
  Inflater<RealStep, ImagePipe<FakeHash, FakeFlash>> inf;
  void begin(uint32_t imageSize) {
    pipe.begin(&h, &f, sector, imageSize);
    inf.begin(&step, &pipe, dict);
  }
};

static std::vector<uint8_t> zImage() {
  uint32_t x = 12345;
  uint8_t blk[300];
  for (auto& b : blk) {
    x = x * 1103515245u + 12345u;
    b = (uint8_t)(x >> 16);
  }
  std::vector<uint8_t> v(kZImageSize);
  for (size_t i = 0; i < v.size(); ++i) v[i] = blk[i % 300];
  return v;
}

static Err feedZ(RealRig& r, const uint8_t* z, size_t n, size_t chunk) {
  for (size_t pos = 0; pos < n; pos += chunk) {
    const size_t k = n - pos < chunk ? n - pos : chunk;
    const Err e = r.inf.feed(z + pos, k);
    if (e != Err::None) return e;
  }
  return Err::None;
}

void test_real_tinfl_python_zlib_stream() {
  const auto img = zImage();
  for (size_t chunk : {236u, 1u, 17u, 240u, 4096u, (unsigned)sizeof kZStream}) {
    static RealRig r;
    r = RealRig();
    r.begin((uint32_t)kZImageSize);
    TEST_ASSERT_TRUE(feedZ(r, kZStream, sizeof kZStream, chunk) == Err::None);
    TEST_ASSERT_TRUE(r.inf.done());
    TEST_ASSERT_TRUE(r.inf.finish() == Err::None);
    TEST_ASSERT_TRUE(r.pipe.finish() == Err::None);
    TEST_ASSERT_EQUAL_UINT32(kZImageSize, r.pipe.written());
    TEST_ASSERT_TRUE(r.f.data == img);  // the image is 3.6 times the dictionary, so the circular buffer wrapped
    TEST_ASSERT_TRUE(r.h.bytes == img);
  }
}

void test_real_tinfl_damaged_streams() {
  static RealRig r;
  // truncated: the stream does not end
  r = RealRig();
  r.begin((uint32_t)kZImageSize);
  TEST_ASSERT_TRUE(feedZ(r, kZStream, sizeof kZStream - 10, 236) == Err::None);
  TEST_ASSERT_TRUE(r.inf.finish() == Err::Incomplete);
  // a flipped bit in the Huffman data or in the adler32 trailer is an error, never a clean end
  for (size_t at : {sizeof kZStream / 2, sizeof kZStream - 1}) {
    std::vector<uint8_t> z(kZStream, kZStream + sizeof kZStream);
    z[at] ^= 0x10;
    r = RealRig();
    r.begin((uint32_t)kZImageSize);
    const Err e = feedZ(r, z.data(), z.size(), 236);
    TEST_ASSERT_TRUE(e != Err::None || r.inf.finish() != Err::None || r.h.bytes != zImage());
    TEST_ASSERT_FALSE(e == Err::None && r.inf.done() && r.h.bytes == zImage());
  }
  // image smaller than the stream produces
  r = RealRig();
  r.begin((uint32_t)kZImageSize - 1);
  TEST_ASSERT_TRUE(feedZ(r, kZStream, sizeof kZStream, 236) == Err::Size);
  // bytes after the zlib trailer
  std::vector<uint8_t> z(kZStream, kZStream + sizeof kZStream);
  z.push_back(0);
  r = RealRig();
  r.begin((uint32_t)kZImageSize);
  TEST_ASSERT_TRUE(feedZ(r, z.data(), z.size(), 236) == Err::Trailing);
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_start_layout_is_44_bytes);
  RUN_TEST(test_start_role_must_be_own);
  RUN_TEST(test_own_role_mapping);
  RUN_TEST(test_start_flags_and_sizes);
  RUN_TEST(test_start_length);
  RUN_TEST(test_start_failure_leaves_output_untouched);
  RUN_TEST(test_slot_fit);
  RUN_TEST(test_phase);
  RUN_TEST(test_phase_timeout_wraps);
  RUN_TEST(test_pipe_sectors_and_tail);
  RUN_TEST(test_pipe_exact_sector_multiple_has_no_tail);
  RUN_TEST(test_pipe_rejects_more_than_image_size);
  RUN_TEST(test_pipe_short_image_fails_at_finish);
  RUN_TEST(test_pipe_flash_failure);
  RUN_TEST(test_inflate_identity_in_chunks);
  RUN_TEST(test_inflate_wraps_the_dictionary);
  RUN_TEST(test_inflate_expansion_drains_more_output);
  RUN_TEST(test_inflate_output_above_image_size);
  RUN_TEST(test_inflate_short_output_fails_at_pipe_finish);
  RUN_TEST(test_inflate_corrupt_stream);
  RUN_TEST(test_inflate_incomplete_stream);
  RUN_TEST(test_inflate_trailing_bytes);
  RUN_TEST(test_inflate_no_progress_does_not_spin);
  RUN_TEST(test_error_text_exists);
  RUN_TEST(test_same_build);
  RUN_TEST(test_real_tinfl_python_zlib_stream);
  RUN_TEST(test_real_tinfl_damaged_streams);
  return UNITY_END();
}
