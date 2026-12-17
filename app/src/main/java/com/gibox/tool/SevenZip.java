package com.gibox.tool;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import org.apache.commons.compress.MemoryLimitException;
import org.apache.commons.compress.PasswordRequiredException;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import com.gibox.tool.ModLibrary.Rejected;

/** Sequential reads also handle solid archives without repeatedly decoding earlier entries. */
final class SevenZip {
    static void extract(File archive, File dest) throws IOException {
        String root = dest.getCanonicalPath() + File.separator;
        long remaining = 2L << 30;
        int count = 0;
        byte[] buffer = new byte[65536];
        try (SevenZFile file = SevenZFile.builder().setFile(archive).setMaxMemoryLimitKiB(128 * 1024).get()) {
            SevenZArchiveEntry entry;
            while ((entry = file.getNextEntry()) != null) {
                if (++count > 5000) throw new Rejected("压缩包文件过多");
                String name = entry.getName();
                if (name == null || name.isEmpty() || entry.isAntiItem()) throw new Rejected("7z 包含不支持的条目");
                name = name.replace('\\', '/');
                File out = new File(dest, name).getCanonicalFile();
                if (name.startsWith("/") || name.matches("^[a-zA-Z]:.*") || !out.getPath().startsWith(root))
                    throw new Rejected("压缩包路径越界：" + name);
                long left = entry.getSize();
                if (left < 0 || left > remaining) throw new Rejected("压缩包解压后超过 2 GB");
                if (entry.isDirectory()) {
                    if (left != 0) throw new Rejected("7z 目录条目异常");
                    Files.createDirectories(out.toPath());
                    continue;
                }
                Files.createDirectories(out.getParentFile().toPath());
                try (OutputStream stream = Files.newOutputStream(out.toPath(), StandardOpenOption.CREATE_NEW)) {
                    int n;
                    while ((n = file.read(buffer)) > 0) {
                        if (n > left) throw new Rejected("7z 文件大小异常");
                        stream.write(buffer, 0, n);
                        left -= n;
                        remaining -= n;
                    }
                    if (left != 0) throw new Rejected("7z 文件不完整：" + name);
                }
            }
        } catch (PasswordRequiredException e) {
            throw new Rejected("暂不支持加密 7z，请先解密后再导入");
        } catch (MemoryLimitException e) {
            throw new Rejected("7z 解压所需内存过大，请使用较小的压缩字典重新打包");
        } catch (IOException e) {
            throw new IOException("7z 解压失败，请检查压缩包是否完整和存储空间是否充足：" + e.getMessage(), e);
        }
    }
}
