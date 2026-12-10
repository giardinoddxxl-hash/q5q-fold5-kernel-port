#!/bin/bash
set -e
P=${PX17:?imposta PX17 alla radice del tree PixelOS}; S=$(cd "$(dirname "$0")" && pwd); O=$S/out; mkdir -p $O
CL=$(ls -d $P/prebuilts/clang/host/linux-x86/clang-r* | sort -V | tail -1)/bin/clang
CRT=$(find $P/out/soong/.intermediates/bionic/libc -name crtbegin_dynamic.o -path "*android_arm64*" | head -1)
CRTE=$(find $P/out/soong/.intermediates/bionic/libc -name crtend_android.o -path "*android_arm64*" | head -1)
CRTSO=$(find $P/out/soong/.intermediates/bionic/libc -name crtbegin_so.o -path "*android_arm64*" | head -1)
CRTSOE=$(find $P/out/soong/.intermediates/bionic/libc -name crtend_so.o -path "*android_arm64*" | head -1)
LIBD=$O/libs; mkdir -p $LIBD
for l in libc libdl liblog; do
  f=$(find $P/out/soong/.intermediates/bionic/libc/$l $P/out/soong/.intermediates/bionic/libdl/$l $P/out/soong/.intermediates/system/logging/liblog/$l -name "$l.so" -path "*android_arm64*shared*" 2>/dev/null | head -1)
  [ -n "$f" ] || f=$(find $P/prebuilts/ndk -name "$l.so" -path "*aarch64*" 2>/dev/null | sort | tail -1)
  echo "$l: $f"; cp "$f" $LIBD/
done
B=$P/bionic/libc
INC="-nostdinc -isystem $B/include -isystem $B/kernel/uapi -isystem $B/kernel/uapi/asm-arm64 -isystem $B/kernel/android/uapi -isystem $(echo $(dirname $CL)/../lib/clang/*/include) -isystem $P/system/logging/liblog/include -isystem $P/external/vulkan-headers/include -isystem $P/frameworks/native/vulkan/include -isystem $P/bionic/libc/system_properties/include"
F="--target=aarch64-linux-android34 -O2 -Wall -Wno-unused-parameter -Wno-missing-field-initializers -Wno-unused-result -fstack-protector-strong"
$CL $F -fPIC -fvisibility=hidden $INC -c $S/fold_reflex_layer.c -o $O/layer.o
$CL --target=aarch64-linux-android34 -fuse-ld=lld -shared -nostdlib -Wl,-soname,libVkLayer_fold_latency.so -Wl,-z,max-page-size=16384 -Wl,--no-undefined \
  $CRTSO $O/layer.o -L$LIBD -lc -ldl -llog $CRTSOE -o $O/libVkLayer_fold_latency.so
$CL $F -fPIE $INC -c $S/q5q_reflex.c -o $O/reflex.o
$CL --target=aarch64-linux-android34 -fuse-ld=lld -pie -nostdlib -Wl,--dynamic-linker=/system/bin/linker64 -Wl,-z,max-page-size=16384 \
  $CRT $O/reflex.o -L$LIBD -lc $CRTE -o $O/q5q_reflex
file $O/libVkLayer_fold_latency.so $O/q5q_reflex
$P/prebuilts/clang/host/linux-x86/llvm-binutils-stable/llvm-nm -D --defined-only $O/libVkLayer_fold_latency.so 2>/dev/null | grep " T " || $(dirname $CL)/llvm-nm -D --defined-only $O/libVkLayer_fold_latency.so | grep " T "
$(dirname $CL)/llvm-readelf -d $O/libVkLayer_fold_latency.so | grep NEEDED
ls -la $O
