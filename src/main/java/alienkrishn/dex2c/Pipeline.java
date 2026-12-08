package alienkrishn.dex2c;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class Pipeline {

    private Pipeline() {
    }

    static void run(Options options) throws Exception {
        List<String> rules = loadRules(options);
        if (!options.allowGlobal && rules.stream().map(String::trim)
                .anyMatch(rule -> rule.equals(".*") || rule.equals("=.*"))) {
            throw new Dex2CException("A global catch-all rule (.*) is not allowed without --allow-global");
        }

        Log.info("Reading " + options.input);
        ApkInfo.Info info = ApkInfo.read(options.input);
        List<DexSource> dexes = ApkInfo.dexes(options.input);
        List<MethodRef> methods = new ArrayList<>();
        for (DexSource dex : dexes) {
            for (var classDef : dex.dexFile().getClasses()) {
                methods.addAll(MethodFilter.methods(dex.entryName(), classDef));
            }
        }
        Log.debug("Classes: " + (methods.isEmpty() ? 0 : methods.stream()
                .map(MethodRef::className).distinct().count()) + ", methods: " + methods.size());

        MethodFilter filter = new MethodFilter(rules, methods, options.skipSynthetic);
        List<MethodRef> candidates = new ArrayList<>();
        for (MethodRef method : methods) {
            if (filter.shouldCompile(method) && method.method().getImplementation() != null) {
                candidates.add(method);
            }
        }
        Log.info("Methods selected: " + candidates.size());
        if (options.dynamicRegister && !options.preR8) {
            Log.warn("RegisterNatives mode: run R8 BEFORE dex2c (pass R8 output as -a) or names may not match. Use --pre-r8 to silence.");
        }
        if (options.packNative && !options.dynamicRegister) {
            throw new Dex2CException("--pack-native requires --dynamic-register (static JNI symbols cannot be proxied by the loader).");
        }
        if (candidates.isEmpty()) {
            throw new Dex2CException("No methods match the filter");
        }

        Compiler compiler = new Dex2CCompiler(options.obfuscate, options.dynamicRegister);
        Map<MethodRef, CompiledMethod> compiled = new LinkedHashMap<>();
        List<String> failed = new ArrayList<>();
        for (MethodRef method : candidates) {
            if (method.jniLongName().length() > 220) {
                Log.warn("Skipping " + method + " (JNI name too long)");
                failed.add(method.filterName());
                continue;
            }
            try {
                CompiledMethod result = compiler.compile(method);
                if (result == null || result.source() == null) {
                    failed.add(method.filterName());
                    continue;
                }
                compiled.put(method, result);
            } catch (Exception e) {
                failed.add(method.filterName());
                if (failed.size() <= 25) {
                    Log.warn("Failed " + method + ": " + e.getMessage());
                    if (Log.verbose()) {
                        e.printStackTrace(System.err);
                    }
                }
            }
        }
        if (compiled.isEmpty()) {
            throw new Dex2CException("No method could be compiled");
        }
        Log.success("Compiled " + compiled.size() + " methods"
                + (failed.isEmpty() ? "" : " (" + failed.size() + " failed)"));

        File work = options.sourceDir != null
                ? options.sourceDir
                : WorkDir.create();
        boolean temporary = options.sourceDir == null;
        try {
            NativeProject project = NativeProject.create(work, options);
            for (Map.Entry<MethodRef, CompiledMethod> entry : compiled.entrySet()) {
                project.writeMethod(entry.getKey().jniLongName(), entry.getValue().source());
            }
            if (options.dynamicRegister) {
                project.writeDynamicRegister(compiled);
            }

            if (options.projectArchive != null) {
                Log.info("Writing native sources to " + options.projectArchive);
                Zips.zip(project.root(), options.projectArchive);
            }

            Map<String, File> libraries = new LinkedHashMap<>();
            if (!options.noBuild) {
                Toolchain toolchain = Toolchain.locate(options.ndk, options.cmake);
                List<String> abis = ApkInfo.chooseAbis(options.input, options.abis,
                        options.ignoreUnsupportedAbis);
                for (String abi : abis) {
                    Log.info("Building " + abi);
                    File built = toolchain.build(project.root(),
                            new File(work, "libs/" + abi), abi, options.api, options);
                    if (options.packNative) {
                        Log.info("Packing " + abi);
                        built = packNative(toolchain, project, work, options, abi, built);
                    }
                    libraries.put(abi, built);
                }
            } else {
                Log.warn("Skipping the native build (--no-build)");
            }

            Set<String> keys = new LinkedHashSet<>();
            for (MethodRef method : compiled.keySet()) {
                keys.add(method.key());
            }
            Log.info("Patching dex...");
            DexPatcher.Result patched = DexPatcher.patch(dexes, keys, info.appClass(),
                    options.libraryName, options.customLoader);

            File output = options.output;
            File unsigned = File.createTempFile("dex2c-unsigned-", ".apk",
                    output.getAbsoluteFile().getParentFile());
            try {
                ApkRepacker.repack(options.input, unsigned, patched.dexFiles(), libraries,
                        patched.createdLoader() ? patched.appClass() : null);
                if (!options.sign) {
                    Files.move(unsigned.toPath(), output.toPath(),
                            StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Log.info("Signing " + output);
                    try {
                        Signer.sign(unsigned, output);
                    } catch (Exception e) {
                        throw new Dex2CException("Failed to sign " + output
                                + ": " + e.getMessage(), e);
                    }
                }
            } finally {
                //noinspection ResultOfMethodCallIgnored
                unsigned.delete();
            }
            writeReport(options, methods, candidates, compiled, failed, output);
            if (options.verify) verifyOutput(output, keys);
            Log.success("Wrote " + output);
            if (!options.sign) {
                Log.warn("Output is unsigned. Sign " + output
                        + " before installing, or rerun with -s/--sign.");
            }
        } finally {
            if (temporary && !options.keepWork) {
                WorkDir.delete(work);
            } else if (temporary) {
                Log.info("Native project kept at " + work);
            }
        }
    }

    private static void writeReport(Options options, List<MethodRef> all, List<MethodRef> candidates,
                                    Map<MethodRef, CompiledMethod> compiled, List<String> failed, File output) throws IOException {
        if (options.reportJson == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"output\": ").append(json(output.getAbsolutePath())).append(",\n");
        sb.append("  \"total_methods\": ").append(all.size()).append(",\n");
        sb.append("  \"selected\": ").append(candidates.size()).append(",\n");
        sb.append("  \"compiled\": ").append(compiled.size()).append(",\n");
        sb.append("  \"failed\": ").append(failed.size()).append(",\n");
        sb.append("  \"compiled_methods\": [\n");
        int i = 0;
        for (MethodRef m : compiled.keySet()) {
            if (i++ > 0) sb.append(",\n");
            sb.append("    ").append(json(m.filterName()));
        }
        sb.append("\n  ],\n  \"failed_methods\": [\n");
        for (int j = 0; j < failed.size(); j++) {
            if (j > 0) sb.append(",\n");
            sb.append("    ").append(json(failed.get(j)));
        }
        sb.append("\n  ]\n}\n");
        File parent = options.reportJson.getAbsoluteFile().getParentFile();
        if (parent != null) parent.mkdirs();
        Files.writeString(options.reportJson.toPath(), sb.toString(), StandardCharsets.UTF_8);
        Log.info("Report: " + options.reportJson);
    }

    private static void verifyOutput(File apk, Set<String> compiledKeys) throws IOException {
        List<DexSource> dexes = ApkInfo.dexes(apk);
        List<String> bad = new ArrayList<>();
        for (DexSource dex : dexes) {
            for (var classDef : dex.dexFile().getClasses()) {
                for (var m : classDef.getMethods()) {
                    String key = Types.descriptor(m.getDefiningClass(), m.getName(), m.getParameterTypes(), m.getReturnType());
                    if (compiledKeys.contains(key) && m.getImplementation() != null) {
                        int flags = m.getAccessFlags();
                        boolean isNative = (flags & com.android.tools.smali.dexlib2.AccessFlags.NATIVE.getValue()) != 0;
                        if (!isNative) bad.add(key);
                    }
                }
            }
        }
        if (!bad.isEmpty()) {
            StringBuilder msg = new StringBuilder("--verify: " + bad.size() + " compiled method(s) still have DEX code:\n");
            for (int i = 0; i < Math.min(20, bad.size()); i++) msg.append("  ").append(bad.get(i)).append('\n');
            throw new Dex2CException(msg.toString());
        }
        Log.success("Verify: all compiled methods are native stubs");
    }

    private static String json(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '"') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else b.append(c);
        }
        return b.append('"').toString();
    }

    private static File packNative(Toolchain toolchain, NativeProject project, File work,
                                   Options options, String abi, File built) throws IOException {
        File payload = new File(work, "payload-" + abi + ".so");
        Files.copy(built.toPath(), payload.toPath(), StandardCopyOption.REPLACE_EXISTING);
        File loaderRoot = new File(work, "pack-" + abi + "/native");
        File loaderNc = new File(loaderRoot, "nc");
        loaderNc.mkdirs();
        String cmake = "cmake_minimum_required(VERSION 3.20)\nproject(dex2c_loader CXX)\nset(CMAKE_CXX_STANDARD 17)\n"
                + "add_library(dex2c SHARED nc/packed_loader.cpp)\n"
                + "target_include_directories(dex2c PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/nc)\n"
                + "target_compile_options(dex2c PRIVATE -fvisibility=hidden)\n"
                + "target_link_options(dex2c PRIVATE \"-Wl,-z,max-page-size=16384\")\n"
                + "target_link_libraries(dex2c log dl)\n";
        Files.writeString(new File(loaderRoot, "CMakeLists.txt").toPath(), cmake, StandardCharsets.UTF_8);
        Packer.writePackedLoader(loaderNc, payload, abi, options);
        return toolchain.build(loaderRoot, new File(work, "libs-packed/" + abi), abi, options.api, options);
    }

    private static List<String> loadRules(Options options) throws IOException {
        List<String> rules = new ArrayList<>();
        if (options.filter != null) {
            if (!options.filter.isFile()) {
                throw new Dex2CException("Filter file not found: " + options.filter);
            }
            rules.addAll(Files.readAllLines(options.filter.toPath(), StandardCharsets.UTF_8));
        }
        rules.addAll(options.filterLines);
        if (rules.isEmpty()) {
            throw new Dex2CException("A filter is required: --filter FILE or --filter-line REGEX");
        }
        return rules;
    }

    static final class Options {

        File input;
        File output;
        File filter;
        File ndk;
        File cmake;
        File sourceDir;
        File projectArchive;
        File reportJson;
        File llvm;
        final List<String> filterLines = new ArrayList<>();
        final List<String> abis = new ArrayList<>();
        boolean allowGlobal;
        boolean skipSynthetic;
        boolean noBuild;
        boolean sign;
        boolean verbose;
        boolean keepWork;
        boolean ignoreUnsupportedAbis;
        boolean obfuscate;
        boolean dynamicRegister;
        boolean ollvm;
        boolean packNative;
        boolean verify;
        boolean preR8;
        Long ollvmSeed;
        int api = 24;
        String customLoader = "alienkrishn.dex2c.Loader";
        String libraryName = "dex2c";
    }
}
