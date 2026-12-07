#include "../../main/cpp/session_origin_guard.h"
#include "../../main/cpp/session_http_response.h"

#include <cstdio>
#include <cstdlib>

namespace {
using Guard = SessionOriginGuard;
void check(bool ok, const char* reason) {
    if (!ok) { std::fprintf(stderr, "FAIL origin guard: %s\n", reason); std::exit(1); }
}
Guard::Response full(const char* tag) { return {200, 0, 0, 0, 0, tag, ""}; }
Guard::Response partial(const char* tag) { return {206, 100, 100, 200, 1000, tag, "identity"}; }
}

int main() {
    Guard::Response parsed{};
    check(SessionHttpResponse::parse(200, "", "", "\"one\"", "", parsed) && parsed.status == 200,
          "parse unbounded full response");
    check(SessionHttpResponse::parse(206, "bytes=100-199", "bytes 100-199/1000", "\"one\"", "", parsed) &&
          parsed.requestedOffset == 100 && parsed.rangeStart == 100 && parsed.rangeEnd == 200 && parsed.totalSize == 1000,
          "parse bounded byte response and convert inclusive end");
    check(SessionHttpResponse::parse(206, "bytes=100-", "Bytes 100-199/1000", "\"one\"", "", parsed),
          "accept open-ended request and case-insensitive range unit");
    check(!SessionHttpResponse::parse(200, "bytes=0-99", "", "\"one\"", "", parsed) &&
          !SessionHttpResponse::parse(206, "bytes=100-199", "bytes 100-200/1000", "\"one\"", "", parsed) &&
          !SessionHttpResponse::parse(206, "bytes=100-", "bytes 100-199/1000 extra", "\"one\"", "", parsed) &&
          !SessionHttpResponse::parse(206, "bytes=18446744073709551616-", "bytes 0-1/2", "\"one\"", "", parsed) &&
          !SessionHttpResponse::parse(206, "bytes=100-", "bytes 100-199/*", "\"one\"", "", parsed) &&
          !SessionHttpResponse::parse(200, "", "", std::string(1025, 'x'), "", parsed),
          "reject ignored, oversized, malformed and unknown-range responses");
    Guard stable;
    check(stable.inspect(full("\"one\"")) == Guard::Result::Accept, "strong initial tag");
    check(stable.inspect(partial("\"one\"")) == Guard::Result::Accept, "same representation on seek");
    check(stable.inspect(partial("\"two\"")) == Guard::Result::Changed, "changed tag invalidates cache");
    check(stable.inspect(partial("\"one\"")) == Guard::Result::InvalidResponse, "rejected guard cannot revive old bytes");

    Guard missing;
    check(missing.inspect(full("")) == Guard::Result::Uncacheable, "missing validator does not enable reuse");
    Guard weak;
    check(weak.inspect(full("W/\"one\"")) == Guard::Result::Uncacheable, "weak validator cannot prove byte identity");
    Guard malformed;
    check(malformed.inspect(full("\"bad\"tag\"")) == Guard::Result::Uncacheable, "invalid quoted tag is rejected");
    Guard encoding;
    auto encoded = full("\"one\""); encoded.contentEncoding = "gzip";
    check(encoding.inspect(encoded) == Guard::Result::Uncacheable, "encoded byte ranges are not mixed");
    Guard ignoredRange;
    auto ignored = full("\"one\""); ignored.requestedOffset = 100;
    check(ignoredRange.inspect(ignored) == Guard::Result::InvalidResponse, "server must honor nonzero seek");
    Guard wrongRange;
    auto wrong = partial("\"one\""); wrong.rangeStart = 101;
    check(wrongRange.inspect(wrong) == Guard::Result::InvalidResponse, "range start must match request");
    Guard changedSize;
    check(changedSize.inspect(partial("\"one\"")) == Guard::Result::Accept, "initial partial response");
    auto resized = partial("\"one\""); resized.totalSize = 1001;
    check(changedSize.inspect(resized) == Guard::Result::Changed, "changed total must not mix data");
    Guard upperCase;
    auto caseEncoding = partial("\"one\""); caseEncoding.contentEncoding = "IDENTITY";
    check(upperCase.inspect(caseEncoding) == Guard::Result::Accept, "identity encoding is case insensitive");
    std::puts("PASS session origin guard");
}
