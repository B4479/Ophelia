#include "../app/src/main/cpp/jni_utf8.h"
#include <cassert>
int main() {
    const std::string text = u8"你😀好";
    assert(complete_utf8_prefix(text, 2) == 0);
    assert(complete_utf8_prefix(text, 3) == 3);
    assert(complete_utf8_prefix(text, 6) == 3);
    assert(complete_utf8_prefix(text, 7) == 7);
    assert(safe_stream_prefix("hello<ST", {"<STOP>"}) == 5);
    assert(safe_stream_prefix("hello<STx", {"<STOP>"}) == 9);
    assert(safe_stream_prefix(text + "<", {"<STOP>"}) == text.size());
    assert(safe_stream_prefix("plain", {}) == 5);
}
