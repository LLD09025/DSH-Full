package com.aifenduan.dshfull.hostapi;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * App 私有握手文件的定位、读取与权限检查。
 *
 * <p>路径约定（两侧必须一致）：</p>
 * <ul>
 *   <li>Android 侧：{@code <filesDir>/dsh-home/host-handshake.json}（本类 {@link #defaultFile}）；</li>
 *   <li>运行时（proot guest）侧：App 把 {@code <filesDir>/dsh-home} 绑定为 {@code /root/.dsh}，
 *       所以插件写的是 {@code /root/.dsh/host-handshake.json}
 *       （{@link #GUEST_PATH}，由 {@code DSH_FULL_HOST_HANDSHAKE} 传给 Node 进程）。</li>
 * </ul>
 *
 * <p>读取约束：必须是普通文件、<= 64 KiB、JSON 严格解析、回环地址；能拿到 POSIX 权限时
 * 还要求只有属主可读（0600 语义）。拿不到权限信息（例如旧 Android 无 java.nio.file）
 * 时跳过权限检查，不因此拒绝启动。</p>
 */
public final class HostHandshakeFiles {

    /** 宿主启动运行时进程时传给 Node 的握手路径（proot guest 内路径）。 */
    public static final String GUEST_PATH = "/root/.dsh/host-handshake.json";

    /** App 私有目录里的相对路径段。 */
    public static final String HOME_DIR_NAME = "dsh-home";
    public static final String FILE_NAME = "host-handshake.json";

    /** 单文件大小上限：握手只有一个对象。 */
    public static final long MAX_BYTES = 64L * 1024L;

    private HostHandshakeFiles() {
    }

    /** {@code <filesDir>/dsh-home/host-handshake.json}。 */
    public static File defaultFile(File appFilesDir) {
        if (appFilesDir == null) {
            throw new IllegalArgumentException("appFilesDir 不能为 null");
        }
        return new File(new File(appFilesDir, HOME_DIR_NAME), FILE_NAME);
    }

    /** 读取并严格校验握手文件；token 只在返回对象内，不会被写进异常。 */
    public static HostHandshake read(File file) throws HostApiException {
        if (file == null) {
            throw HostApiException.handshakeMissing("文件路径为 null");
        }
        if (!file.exists()) {
            throw HostApiException.handshakeMissing("文件不存在：" + file.getAbsolutePath());
        }
        if (!file.isFile()) {
            throw HostApiException.handshakeMissing("不是普通文件：" + file.getAbsolutePath());
        }
        long length = file.length();
        if (length <= 0L) {
            throw HostApiException.handshakeInvalid("文件为空");
        }
        if (length > MAX_BYTES) {
            throw HostApiException.handshakeInvalid("文件过大：" + length + " bytes");
        }
        Boolean ownerOnly = ownerOnlyPermissions(file);
        if (ownerOnly != null && !ownerOnly.booleanValue()) {
            // 双保险：虽然 filesDir 本身是 App 私有，但握手文件按约定必须是 0600。
            throw HostApiException.handshakeInvalid("权限过宽：握手文件必须只有属主可读写（应 0600）");
        }
        String text = readUtf8(file);
        return HostHandshake.fromJsonText(text);
    }

    /** 读取全部字节为 UTF-8 文本（不带 BOM 处理：host 插件写的是纯 UTF-8）。 */
    public static String readUtf8(File file) throws HostApiException {
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] buffer = new byte[4096];
            StringBuilder sb = new StringBuilder(512);
            int read;
            long total = 0L;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_BYTES) {
                    throw HostApiException.handshakeInvalid("文件过大，超过 " + MAX_BYTES + " bytes");
                }
                sb.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
            }
            return sb.toString();
        } catch (IOException error) {
            throw HostApiException.handshakeMissing("读取失败：" + error.getMessage());
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // 只读文件，关闭失败不影响结果
                }
            }
        }
    }

    /**
     * 检查"只有属主可读写"（0600 语义）。
     *
     * @return {@code TRUE} 通过、{@code FALSE} 权限过宽、{@code null} 当前平台拿不到 POSIX 权限
     *         （Android API 24/25 没有 java.nio.file），此时由调用方跳过检查。
     */
    public static Boolean ownerOnlyPermissions(File file) {
        // 用反射，避免在 API 24/25 上链接 java.nio.file.* 导致 NoClassDefFoundError。
        try {
            Class<?> pathClass = Class.forName("java.nio.file.Path");
            Class<?> filesClass = Class.forName("java.nio.file.Files");
            Class<?> linkOptionArray = Class.forName("[Ljava.nio.file.LinkOption;");
            Method toPath = File.class.getMethod("toPath");
            Method getPosix = filesClass.getMethod("getPosixFilePermissions", pathClass, linkOptionArray);
            Object path = toPath.invoke(file);
            Object options = java.lang.reflect.Array.newInstance(
                    Class.forName("java.nio.file.LinkOption"), 0);
            Object permissions = getPosix.invoke(null, path, options);
            if (!(permissions instanceof Set)) {
                return null;
            }
            for (Object permission : (Set<?>) permissions) {
                String name = String.valueOf(permission);
                // OWNER_READ / OWNER_WRITE / OWNER_EXECUTE 之外一律视为过宽
                if (!"OWNER_READ".equals(name) && !"OWNER_WRITE".equals(name) && !"OWNER_EXECUTE".equals(name)) {
                    return Boolean.FALSE;
                }
            }
            return Boolean.TRUE;
        } catch (Throwable unavailable) {
            return null;
        }
    }
}
