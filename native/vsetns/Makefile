RUST_MANIFEST := ../rust/Cargo.toml
RUST_TARGET := aarch64-unknown-linux-musl
RUST_BIN := ../rust/target/$(RUST_TARGET)/release/vsetns
RUST_SRCS := $(RUST_MANIFEST) ../rust/.cargo/config.toml ../rust/vsetns/Cargo.toml ../rust/vsetns/src/main.rs

NDK_HOME ?= $(ANDROID_NDK_HOME)
ifeq ($(strip $(NDK_HOME)),)
ifneq ($(strip $(ANDROID_HOME)),)
NDK_HOME := $(lastword $(sort $(wildcard $(ANDROID_HOME)/ndk/*)))
endif
endif
NDK_BIN ?= $(NDK_HOME)/toolchains/llvm/prebuilt/linux-x86_64/bin
CC := $(NDK_BIN)/aarch64-linux-android30-clang
STRIP := $(NDK_BIN)/llvm-strip

CFLAGS := -O2 -Wall -Wextra -Werror -fPIE -ffunction-sections -fdata-sections
LDFLAGS := -pie -Wl,--gc-sections -Wl,-z,max-page-size=16384

OUT := prebuilt/arm64-v8a/vsetns

.PHONY: all c-fallback clean

all: $(OUT)

$(OUT): $(RUST_SRCS)
	cargo build --manifest-path $(RUST_MANIFEST) --release --target $(RUST_TARGET) -p vsetns
	@mkdir -p $(dir $@)
	cp $(RUST_BIN) $@

c-fallback: vsetns.c
	@test -x "$(CC)" || { echo "Missing NDK clang at $(CC); set ANDROID_NDK_HOME or NDK_BIN" >&2; exit 1; }
	@mkdir -p $(dir $(OUT))
	$(CC) $(CFLAGS) $(LDFLAGS) -o $(OUT) $<
	$(STRIP) --strip-all $(OUT)

clean:
	rm -rf prebuilt
