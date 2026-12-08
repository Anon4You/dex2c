# dex2c

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Java 17](https://img.shields.io/badge/java-17-blue.svg)](https://openjdk.org/)
[![Gradle](https://img.shields.io/badge/gradle-9-green.svg)](https://gradle.org/)
[![Version](https://img.shields.io/badge/version-0.2.0-blue.svg)](build.gradle)

Dalvik-to-C++ JNI compiler for Termux.

`dex2c` takes an Android APK, compiles selected Java/Kotlin methods from
Dalvik bytecode into C++ JNI functions, marks the original methods `native`,
and repacks the APK with a generated `libdex2c.so`. The native library loads
before the application class, and the patched methods call into the compiled
code.

This is a full Java port of [codehasan/dex2c](https://github.com/codehasan/dex2c),
packaged as a single runnable jar. The C++ runtime is bundled inside the jar,
so no external project template is needed.

## Contents

- [Features](#features)
- [Requirements](#requirements)
- [Installation](#installation)
- [Quick start](#quick-start)
- [Usage examples](#usage-examples)
- [Filters](#filters)
- [Options](#options)
- [OLLVM obfuscation](#ollvm-obfuscation)
- [Packing the native library](#packing-the-native-library)
- [Verification and reports](#verification-and-reports)
- [How it works](#how-it-works)
- [ABIs](#abis)
- [Signing](#signing)
- [Building from source](#building-from-source)
- [Project layout](#project-layout)
- [Limitations](#limitations)
- [Credits](#credits)

## Features

- Compiles selected methods ahead of time to optimized native code.
- No apktool round trip: reads DEX with dexlib2, patches only selected
  methods, reads the binary manifest with ARSCLib, and repacks the ZIP
  directly.
- Multi-dex APK support.
- Regex, exact-match, and keep filters, plus `@Dex2C` annotations.
- Per-ABI builds for `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`, and
  `riscv64`.
- `RegisterNatives` mode for APKs that load classes through custom class
  loaders.
- Optional string-constant obfuscation.
- OLLVM code obfuscation (flattening, bogus control flow, substitution) with
  `--ollvm`.
- Optional packed native library that decrypts itself in memory
  (`--pack-native`).
- Build verification and JSON reporting (`--verify`, `--report-json`).
- Automatic loader generation when the APK has no `Application` class.
- Native project export without building (`--no-build`, `--source-dir`,
  `--project-archive`).
- Optional signing with the bundled test key.

## Requirements

When installing from TermuxVoid, the required tools are installed for you.

Building from source or running the jar directly requires:

- JDK 17 or newer
- Android NDK
- CMake on `PATH`

On Termux, these are detected automatically:

```text
$PREFIX/opt/android-ndk
cmake (from PATH)
```

Override the NDK with `ANDROID_NDK_HOME`, `ANDROID_NDK_ROOT`, or `--ndk`.
Override cmake with `--cmake`.

OLLVM obfuscation additionally needs the `ollvm-termux` package from
TermuxVoid. Only that build is supported; see
[OLLVM obfuscation](#ollvm-obfuscation).

## Installation

From the [TermuxVoid repository](https://termuxvoid.github.io):

```bash
pkg install dex2c
```

Verify the installation:

```bash
dex2c --version
dex2c --help
```

## Quick start

1. Create a filter file listing the methods to compile:

```text
# filter.txt
Lcom/example/app/Utils;
```

2. Run dex2c:

```bash
dex2c -a app.apk -o app-dex2c.apk -f filter.txt
```

3. The output APK is unsigned by default. Sign it with the bundled test key
   to install it directly:

```bash
dex2c -a app.apk -o app-dex2c.apk -f filter.txt -s
```

If `-o` is omitted, the output is written next to the input as
`<input>-dex2c.apk`.

## Usage examples

### Compile a whole package

```text
# filter.txt
Lcom/example/app/
```

```bash
dex2c -a app.apk -o app-dex2c.apk -f filter.txt
```

### Compile one exact method

```text
# filter.txt
=Lcom/example/app/MainActivity;onCreate(Landroid/os/Bundle;)V
```

### Exclude methods from a broader rule

```text
# filter.txt
Lcom/example/app/
!Lcom/example/app/Utils;debug.*
```

### Use `RegisterNatives` instead of exported JNI symbols

Useful when classes are loaded through custom class loaders:

```bash
dex2c -a app.apk -o out.apk -f filter.txt -d
```

Run R8 **before** dex2c and pass the R8 output as `-a`, so class and method
names match. `--pre-r8` silences the reminder:

```bash
dex2c -a app-r8.apk -o out.apk -f filter.txt -d --pre-r8
```

### Obfuscate embedded string constants

```bash
dex2c -a app.apk -o out.apk -f filter.txt -p
```

### Build only selected ABIs

```bash
dex2c -a app.apk -o out.apk -f filter.txt \
  --abi arm64-v8a,armeabi-v7a
```

### Set the minimum API level

```bash
dex2c -a app.apk -o out.apk -f filter.txt --api 26
```

### Add filter rules on the command line

```bash
dex2c -a app.apk -o out.apk -f filter.txt \
  --filter-line 'Lcom/example/app/net/'
```

### Export the native project without building

```bash
dex2c -a app.apk -o out.apk -f filter.txt \
  --no-build --source-dir project --project-archive project.zip
```

`--keep-work` keeps the temporary native project of a normal build for
inspection.

## Filters

A filter file contains one rule per line. Blank lines and lines starting with
`#` are ignored.

| Rule | Meaning |
| --- | --- |
| `regex` | Compile matching methods |
| `=fullName` | Compile only an exact match |
| `!regex` | Keep matching methods as Dalvik (never compile) |

The full method name has no `->`:

```text
Lcom/example/app/Foo;method(I)V
```

The `find()` matcher is used, so `Lcom/example/app/` matches every method in
that package. The catch-all rule `.*` is refused unless `--allow-global` is
passed; it is not recommended.

Methods annotated with `@Dex2C` on the class or method are compiled
automatically. Native methods, `<clinit>`, and overloads that differ only by
return type are skipped. Synthetic methods are converted by default; use
`--skip-synthetic` to skip them.

## Options

| Option | Description |
| --- | --- |
| `-a, --input <apk>` | Input APK (also accepted as a positional argument) |
| `-o, --output <apk>` | Output APK (default: `<input>-dex2c.apk`) |
| `-f, --filter <file>` | Method filter file |
| `--filter-line <regex>` | Additional filter rule; can be repeated |
| `--allow-global` | Allow the `.*` catch-all rule (not recommended) |
| `--skip-synthetic` | Skip synthetic methods (default: convert them) |
| `-d, --dynamic-register` | Export native methods with `RegisterNatives` |
| `--pre-r8` | Silence the "run R8 first" reminder for `-d` |
| `-p, --obfuscate` | Obfuscate embedded string constants |
| `--abi <abi[,abi]>` | ABIs to build (default: ABIs present in the APK) |
| `--ignore-unsupported-abis` | Skip APK ABIs the NDK cannot build |
| `--api <level>` | Minimum Android API (default: 24) |
| `--ollvm` | Enable OLLVM passes (flattening, bcf, substitution) |
| `--ollvm-seed <N>` | Seed for OLLVM passes (default: hash of input name) |
| `--llvm <dir>` | `ollvm-termux` dir (default: `$PREFIX/opt/ollvm-termux/<latest>`) |
| `--pack-native` | Pack/encrypt the built `.so` (requires `-d`) |
| `--verify` | Fail if selected methods still have a DEX body |
| `--report-json <file>` | Write a JSON converted/failed method report |
| `--no-build` | Generate the native sources only |
| `--source-dir <dir>` | Write and keep the native project |
| `--project-archive <zip>` | Write the native project to a zip |
| `--keep-work` | Keep the temporary native project |
| `--custom-loader <class>` | Loader class when the APK has no `Application` class |
| `--ndk <dir>` | Android NDK directory |
| `--cmake <file>` | cmake executable |
| `-s, --sign` | Sign the output with the bundled Android test key |
| `-v, --verbose` | Verbose output |
| `-h, --help` | Show help and exit |
| `-V, --version` | Print version and exit |

Run `dex2c --help` for the full option list.

## OLLVM obfuscation

`--ollvm` runs OLLVM passes on the generated native methods:

- `flattening` — dispatcher-based control-flow flattening
- `bcf` — bogus control flow with opaque predicates and fake edges
- `substitution` — instruction substitution with equivalent idioms

The stock NDK clang does not include these passes. Install the
[`ollvm-termux`](https://github.com/Anon4You/ollvm-termux) package from
TermuxVoid:

```bash
pkg install ollvm-termux
```

`ollvm-termux` is the only supported OLLVM build. It is compiled into the
same LLVM 21 line as the NDK r30 clang, so its flags and resource layout match
the Android toolchain. Plain LLVM builds and other OLLVM forks are not
supported.

When installed under `$PREFIX/opt/ollvm-termux/<latest>`, it is picked up
automatically:

```bash
dex2c -a app.apk -o out.apk -f filter.txt --ollvm
```

`--llvm` pins a specific `ollvm-termux` tree instead of the latest one:

```bash
dex2c -a app.apk -o out.apk -f filter.txt --ollvm \
  --llvm $PREFIX/opt/ollvm-termux/21.r30
```

Reproducible runs with an explicit seed:

```bash
dex2c -a app.apk -o out.apk -f filter.txt --ollvm --ollvm-seed 12345
```

The passes are applied only to the generated `Java_*` sources; the bundled
runtime is compiled normally, which keeps build times reasonable.

## Packing the native library

`--pack-native` encrypts the built library on disk and embeds it in a small
loader that decrypts it in memory at load time (`memfd_create` + `dlopen` of
`/proc/self/fd/<n>`, with a temporary-file fallback). The payload is zeroed
after loading.

It requires `-d` because the loader forwards `JNI_OnLoad` and registration:

```bash
dex2c -a app.apk -o out.apk -f filter.txt -d --pack-native
```

This hides the library from casual static inspection. The key is embedded in
the loader, so it is obfuscation, not real key management.

## Verification and reports

`--verify` re-reads the output APK and fails the run if any compiled method
still has a real DEX body. `--report-json` writes a report of selected,
compiled, and failed methods:

```bash
dex2c -a app.apk -o out.apk -f filter.txt -d --verify \
  --report-json report.json
```

Example report:

```json
{
  "output": "/work/out.apk",
  "total_methods": 412,
  "selected": 30,
  "compiled": 30,
  "failed": 0,
  "compiled_methods": [
    "Lcom/example/app/Utils;parse(Ljava/lang/String;)I"
  ],
  "failed_methods": []
}
```

## How it works

1. Parse all `classes*.dex` files and select methods with the filter.
2. Convert Dalvik bytecode to SSA-style IR and emit C++ JNI source.
3. Patch the dex files: compiled methods become `native`, and the
   application class loads `libdex2c.so` from a static initializer.
4. Build `libdex2c.so` with the NDK for the requested ABIs (optionally
   through an OLLVM-capable clang).
5. Optionally encrypt the library and build a loader that decrypts it in
   memory.
6. Repack the APK and remove stale signatures.
7. Optionally sign the result.

If the APK has no `Application` class, a loader class is generated and set in
the manifest. Use `--custom-loader` to choose its name.

## ABIs

When the input APK contains `lib/<abi>/` directories, only those ABIs are
built. Otherwise the default is `arm64-v8a` plus `armeabi-v7a`. Supported
ABIs are `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`, and `riscv64`.
`--ignore-unsupported-abis` skips APK ABIs the NDK cannot build instead of
failing the run.

## Signing

The output APK is **unsigned by default**. With `-s`/`--sign`, it is signed
with the bundled Android test key (the same key used by Qrylz). This key is
public and must not be used for production releases.

## Building from source

```bash
./gradlew shadowJar
```

The runnable jar is written to `build/libs/dex2c.jar`. Copy it to your
working directory and run it by name:

```bash
cp build/libs/dex2c.jar .
java -jar dex2c.jar -a app.apk -o app-dex2c.apk -f filter.txt
```

## Project layout

| Path | Contents |
| --- | --- |
| `src/main/java/alienkrishn/dex2c/Dex2C.java` | Command line interface |
| `.../Pipeline.java` | End-to-end compile, patch, build, and sign pipeline |
| `.../DexSource.java`, `.../ApkInfo.java` | APK and multi-dex inspection |
| `.../IrBuilder.java`, `.../Graph.java`, `.../Dex2CCompiler.java` | Dalvik-to-C++ compiler |
| `.../DexPatcher.java`, `.../ApkRepacker.java` | DEX patching and APK repacking |
| `.../NativeProject.java`, `.../Toolchain.java` | Native project generation and NDK build |
| `.../Packer.java` | Native library packing and in-memory loader |
| `.../Signer.java` | APK signing |
| `native/nc/` | Bundled C++ runtime |

## Limitations

- APK input only.
- `--api` defaults to 24.
- Methods using bytecode the compiler cannot handle are skipped with a
  warning; the rest of the APK is still processed.
- `arm64-v8a` is the primary tested ABI. Other ABIs build but have not been
  exercised as heavily.
- `--dynamic-register` is useful for classes loaded through custom class
  loaders.
- `--pack-native` requires `--dynamic-register`; it hides the library from
  static inspection but is not a substitute for real key management.
- `--ollvm` requires the `ollvm-termux` package (or `--llvm` pointing at an
  `ollvm-termux` tree). Stock NDK clang and other LLVM/LLVM forks do not
  include the passes.

## Credits

- Upstream design and runtime: [codehasan/dex2c](https://github.com/codehasan/dex2c)
- APK reading/repacking: [ARSCLib](https://github.com/REAndroid/ARSCLib)
- Dex parsing/writing: [smali/dexlib2](https://github.com/google/smali)
- APK signing: [apksig](https://android.googlesource.com/platform/tools/apksig)
- Command line interface: [Picocli](https://github.com/remkop/picocli)
- OLLVM passes: [Anon4You/ollvm-termux](https://github.com/Anon4You/ollvm-termux)

## License

The bundled native runtime is licensed under Apache-2.0; see
`native/nc/LICENSE`. The rest of this project is MIT licensed; see `LICENSE`.
