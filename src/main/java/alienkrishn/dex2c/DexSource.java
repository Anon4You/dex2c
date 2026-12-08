package alienkrishn.dex2c;

import com.android.tools.smali.dexlib2.iface.DexFile;

final class DexSource {

    private final String entryName;
    private final DexFile dexFile;
    private final byte[] bytes;

    DexSource(String entryName, DexFile dexFile, byte[] bytes) {
        this.entryName = entryName;
        this.dexFile = dexFile;
        this.bytes = bytes;
    }

    String entryName() {
        return entryName;
    }

    DexFile dexFile() {
        return dexFile;
    }

    byte[] bytes() {
        return bytes;
    }
}
