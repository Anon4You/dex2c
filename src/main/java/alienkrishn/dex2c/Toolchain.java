package alienkrishn.dex2c;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Locates the Android NDK and cmake, then builds one ABI.
 */
final class Toolchain {

    private final File ndk;
    private final String cmake;

    private Toolchain(File ndk, String cmake) {
        this.ndk = ndk;
        this.cmake = cmake;
    }

    File ndk() {
        return ndk;
    }

    static Toolchain locate(File ndkOption, File cmakeOption) {
        File ndk = ndkOption != null ? ndkOption : defaultNdk();
        File cmake = cmakeOption != null ? cmakeOption : findOnPath("cmake");

        if (ndk == null || !new File(ndk, "build/cmake/android.toolchain.cmake").isFile()) {
            throw new Dex2CException("Android NDK not found. Set ANDROID_NDK_HOME or pass --ndk.");
        }
        if (cmake == null) {
            throw new Dex2CException("cmake not found. Install cmake or pass --cmake.");
        }
        String cmakeCmd = cmake.getAbsolutePath();
        Log.debug("NDK: " + ndk);
        Log.debug("cmake: " + cmakeCmd);
        return new Toolchain(ndk, cmakeCmd);
    }


    private static String termuxPrefix() {
        String prefix = System.getenv("PREFIX");
        return prefix == null || prefix.isBlank()
                ? "/data/data/com.termux/files/usr"
                : prefix;
    }

    static File defaultNdk() {
        for (String name : new String[]{"ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "ANDROID_NDK"}) {
            String value = System.getenv(name);
            if (value != null && !value.isBlank()) {
                return new File(value);
            }
        }
        File termux = new File(termuxPrefix(), "opt/android-ndk");
        if (new File(termux, "source.properties").isFile()
                || new File(termux, "build/cmake/android.toolchain.cmake").isFile()) {
            return termux;
        }
        return null;
    }



    private static File findOnPath(String name) {
        String path = System.getenv("PATH");
        if (path == null) {
            return null;
        }
        for (String dir : path.split(File.pathSeparator)) {
            File candidate = new File(dir, name);
            if (candidate.isFile() && candidate.canExecute()) {
                return candidate;
            }
        }
        return null;
    }

    static File defaultLlvm() {
        File base = new File(termuxPrefix(), "opt/ollvm-termux");
        File[] versions = base.listFiles(File::isDirectory);
        if (versions == null) {
            return null;
        }
        Arrays.sort(versions, java.util.Comparator.comparing(File::getName).reversed());
        for (File version : versions) {
            if (new File(version, "bin/clang").isFile()) {
                return version;
            }
        }
        return null;
    }

    private File writeOllvmToolchain(File projectDir, File llvm) throws IOException {
        File resourceDir = ndkClangResourceDir();
        if (resourceDir == null) {
            throw new IOException("cannot find NDK clang resource dir");
        }
        File file = new File(projectDir.getParentFile(), "ollvm-toolchain.cmake");
        String content = "include(\""
                + new File(ndk, "build/cmake/android.toolchain.cmake").getAbsolutePath() + "\")\n"
                + "set(CMAKE_C_COMPILER \"" + new File(llvm, "bin/clang").getAbsolutePath() + "\")\n"
                + "set(CMAKE_CXX_COMPILER \"" + new File(llvm, "bin/clang++").getAbsolutePath() + "\")\n"
                + "set(CMAKE_C_FLAGS \"-resource-dir=" + resourceDir.getAbsolutePath()
                + " ${CMAKE_C_FLAGS}\")\n"
                + "set(CMAKE_CXX_FLAGS \"-resource-dir=" + resourceDir.getAbsolutePath()
                + " ${CMAKE_CXX_FLAGS}\")\n";
        Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
        return file;
    }

    private File ndkClangResourceDir() {
        File prebuilt = new File(ndk, "toolchains/llvm/prebuilt");
        File[] roots = prebuilt.listFiles();
        if (roots == null) {
            return null;
        }
        String host = System.getProperty("os.arch").contains("aarch64")
                ? "linux-arm64" : "linux-x86_64";
        Arrays.sort(roots, (a, b) -> Boolean.compare(
                b.getName().equals(host), a.getName().equals(host)));
        for (File root : roots) {
            File clangLib = new File(root, "lib/clang");
            File[] versions = clangLib.listFiles(File::isDirectory);
            if (versions == null) {
                continue;
            }
            for (File version : versions) {
                if (new File(version, "include").isDirectory()) {
                    return version;
                }
            }
        }
        return null;
    }

    File build(File projectDir, File outputDir, String abi, int api, Pipeline.Options options) {
        File buildDir = new File(projectDir.getParentFile(), "build-" + abi);
        boolean ninja = findOnPath("ninja") != null;
        File toolchainFile = new File(ndk, "build/cmake/android.toolchain.cmake");
        if (options != null && options.ollvm) {
            File llvm = options.llvm != null ? options.llvm : defaultLlvm();
            if (llvm != null && new File(llvm, "bin/clang").isFile()
                    && new File(llvm, "bin/clang++").isFile()) {
                try {
                    toolchainFile = writeOllvmToolchain(projectDir, llvm);
                    Log.debug("OLLVM clang: " + llvm);
                } catch (IOException e) {
                    Log.warn("Cannot prepare OLLVM toolchain (" + e.getMessage()
                            + "); using NDK clang.");
                }
            } else {
                Log.warn("OLLVM clang not found"
                        + (llvm == null ? " (install ollvm-termux or pass --llvm)" : ": " + llvm)
                        + "; using NDK clang.");
            }
        }
        List<String> configure = new ArrayList<>(Arrays.asList(
                cmake,
                "-S", projectDir.getAbsolutePath(),
                "-B", buildDir.getAbsolutePath(),
                "-DCMAKE_TOOLCHAIN_FILE=" + toolchainFile,
                "-DANDROID_ABI=" + abi,
                "-DANDROID_PLATFORM=android-" + api,
                "-DANDROID_STL=c++_static",
                "-DCMAKE_BUILD_TYPE=Release"));
        if (ninja) {
            configure.add("-G");
            configure.add("Ninja");
            configure.add("-DCMAKE_NINJA_FORCE_RESPONSE_FILE=ON");
        }
        run(configure, projectDir);

        List<String> build = Arrays.asList(
                cmake, "--build", buildDir.getAbsolutePath(),
                "--parallel", String.valueOf(Math.max(1,
                Runtime.getRuntime().availableProcessors() - 1)));
        run(build, projectDir);

        File so = findLibrary(buildDir, "libdex2c.so");
        if (so == null) {
            throw new Dex2CException("Native build did not produce libdex2c.so for " + abi);
        }
        outputDir.mkdirs();
        File target = new File(outputDir, "libdex2c.so");
        try {
            java.nio.file.Files.copy(so.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new Dex2CException("Cannot copy " + so + " to " + target, e);
        }
        return target;
    }

    private static File findLibrary(File dir, String name) {
        File[] files = dir.listFiles();
        if (files == null) {
            return null;
        }
        for (File file : files) {
            if (file.isDirectory()) {
                File found = findLibrary(file, name);
                if (found != null) {
                    return found;
                }
            } else if (file.getName().equals(name)) {
                return file;
            }
        }
        return null;
    }

    private void run(List<String> command, File workingDir) {
        Log.debug("exec: " + String.join(" ", command));
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(workingDir)
                .redirectErrorStream(true);
        List<String> tail = new ArrayList<>();
        try {
            Process process = builder.start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    tail.add(line);
                    if (tail.size() > 60) {
                        tail.remove(0);
                    }
                    if (Log.verbose()) {
                        Log.raw(Ansi.dim("  " + line));
                    }
                }
            }
            int code = process.waitFor();
            if (code != 0) {
                StringBuilder message = new StringBuilder(
                        "Native command failed (exit " + code + "): "
                                + String.join(" ", command));
                for (String line : tail) {
                    message.append('\n').append("  ").append(line);
                }
                throw new Dex2CException(message.toString());
            }
        } catch (IOException e) {
            throw new Dex2CException("Cannot run " + command.get(0), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Dex2CException("Interrupted while running " + command.get(0), e);
        }
    }
}
