// SPDX-License-Identifier: GPL-3.0-only
package com.gibox.tool;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Exercises INI conversion only. Replace texture decoding with a one-pixel content fingerprint. */
public final class IniSamplePack {
    public static void main(String[] args) throws Exception {
        ModelConverter.Options options = new ModelConverter.Options().variants(true);
        options.resourceOnly = options.indexedVulkan = options.sharedIni = true;
        StringBuilder log = new StringBuilder();
        try {
            ModelConverter.convert(new File(args[0]), null, new File(args[1]), 0, options,
                image -> ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(1).putInt(1).putInt(Arrays.hashCode(image)).array(), log);
        } catch (Exception e) {
            System.err.println(log);
            throw e;
        }
    }
}
