package alienkrishn.dex2c;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Random;

final class Packer {
    private Packer() {}

    static void writePackedLoader(File ncDir, File so, String abi, Pipeline.Options options) throws IOException {
        byte[] plain = Files.readAllBytes(so.toPath());
        long seed = options.ollvmSeed != null ? options.ollvmSeed : (options.input == null ? 0 : options.input.getName().hashCode());
        byte[] key = makeKey(seed, abi);
        byte[] enc = xor(plain, key);
        Files.writeString(new File(ncDir, "packed_payload.h").toPath(), toCArray(enc, key), StandardCharsets.UTF_8);
        Files.writeString(new File(ncDir, "packed_loader.cpp").toPath(), LOADER, StandardCharsets.UTF_8);
        // shortcut: replaces built so with loader that memfd-loads encrypted payload; key lives in loader binary (obfuscation, not strong crypto). Upgrade: runtime-derived/split key + anti-dump.
    }

    private static byte[] makeKey(long seed, String abi) {
        Random r = new Random(seed ^ abi.hashCode());
        byte[] k = new byte[32];
        r.nextBytes(k);
        for (int i = 0; i < k.length; i++) if (k[i] == 0) k[i] = 7;
        return k;
    }

    private static byte[] xor(byte[] data, byte[] key) {
        byte[] out = new byte[data.length];
        for (int i = 0; i < data.length; i++) out[i] = (byte) (data[i] ^ key[i % key.length]);
        return out;
    }

    private static String toCArray(byte[] enc, byte[] key) {
        StringBuilder sb = new StringBuilder();
        sb.append("#pragma once\n#include <stddef.h>\n#include <stdint.h>\nstatic unsigned char g_payload[] = {");
        for (int i = 0; i < enc.length; i++) {
            if (i % 16 == 0) sb.append("\n");
            sb.append(enc[i] & 0xff).append(',');
        }
        sb.append("\n};\nstatic size_t g_payload_len = ").append(enc.length).append(";\n");
        sb.append("static unsigned char g_key[] = {");
        for (int i = 0; i < key.length; i++) { if (i>0) sb.append(','); sb.append(key[i] & 0xff); }
        sb.append("};\nstatic size_t g_key_len = ").append(key.length).append(";\n");
        return sb.toString();
    }

    private static final String LOADER = ""
        + "#include <jni.h>\n#include <dlfcn.h>\n#include <unistd.h>\n#include <sys/syscall.h>\n#include <sys/mman.h>\n#include <string.h>\n#include <stdio.h>\n#include <stdlib.h>\n"
        + "#include \"packed_payload.h\"\n"
        + "static void* g_real = nullptr;\n"
        + "static int make_memfd(const char* name){\n"
        + "#ifdef SYS_memfd_create\n  int fd = (int)syscall(SYS_memfd_create, name, 0);\n  if(fd>=0) return fd;\n#endif\n"
        + "  char p[] = \"/data/local/tmp/d2cXXXXXX\"; int fd = mkstemp(p); if(fd>=0) unlink(p); return fd;\n}\n"
        + "static void dec(){ for(size_t i=0;i<g_payload_len;i++) g_payload[i]^=g_key[i%g_key_len]; }\n"
        + "__attribute__((constructor)) static void init_pack(){\n"
        + "  dec(); int fd = make_memfd(\"dex2c\"); if(fd<0) return;\n"
        + "  size_t off=0; while(off<g_payload_len){ ssize_t w=write(fd,(const char*)g_payload+off,g_payload_len-off); if(w<=0) break; off+= (size_t)w; }\n"
        + "  char path[64]; snprintf(path,sizeof(path),\"/proc/self/fd/%d\",fd);\n"
        + "  g_real = dlopen(path, RTLD_NOW); memset(g_payload,0,g_payload_len); /* keep fd open */\n"
        + "}\n"
        + "extern \"C\" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* reserved){\n"
        + "  if(!g_real) return JNI_ERR;\n"
        + "  typedef jint (*t)(JavaVM*,void*); t fn=(t)dlsym(g_real,\"JNI_OnLoad\"); if(fn) return fn(vm,reserved);\n"
        + "  return JNI_VERSION_1_6;\n"
        + "}\n";
}
