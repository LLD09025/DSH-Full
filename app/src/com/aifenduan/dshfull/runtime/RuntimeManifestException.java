package com.aifenduan.dshfull.runtime;

/**
 * 安装器/清单校验的失败原因。错误码是稳定契约：UI 与诊断按 code 展示人话，不改 message。
 */
public final class RuntimeManifestException extends Exception {

    /** 稳定错误码（与 runtime-host.md 的 E_* 对应关系见各自注释）。 */
    public enum Code {
        BAD_JSON,                 // 不是合法 JSON / 结构不对
        UNSUPPORTED_SCHEMA,       // schemaVersion 不认识
        UNSUPPORTED_PRODUCT,      // product 不是 DSH
        BAD_MANIFEST_ID,          // manifestId 非法
        BAD_VERSION,              // runtime.version 非法或不安全
        BAD_ABI,                  // abi 缺失/非法
        ABI_MISMATCH,             // 与设备 ABI 不符
        MIN_SDK_TOO_HIGH,         // 设备 SDK 低于要求
        PATH_UNSAFE,              // 绝对路径/../// /控制字符/保留名 → 路径穿越
        DUPLICATE_PATH,           // 同一路径（大小写不敏感）出现两次
        TOO_MANY_FILES,           // 条目数超上限
        FILE_TOO_LARGE,           // 单文件超上限
        TREE_TOO_LARGE,           // 总量超上限
        ENTRY_MISSING,            // entry 未在文件清单里
        REQUIRED_FILE_MISSING,    // requiredFiles 未在文件清单里
        MISSING_FILE,             // staging 里缺清单要求的文件
        UNEXPECTED_FILE,          // staging 里有清单外文件
        SYMLINK,                  // 遇到符号链接（首版一律拒绝）
        NOT_REGULAR,              // 非普通文件/目录
        SIZE_MISMATCH,            // 文件大小不符
        HASH_MISMATCH,            // 单文件 sha256 不符
        TREE_DIGEST_MISMATCH,     // 整树摘要不符
        TARGET_CONFLICT,          // versions/<version> 已存在且内容不符
        ACTIVATION_FAILED,        // 目录切换/指针写入失败（current 保持不变）
        ROLLBACK_UNAVAILABLE,     // 没有可用的 previous
        ROLLBACK_FAILED,          // previous 校验不过
        ONLINE_SIGNATURE_REQUIRED,// 网络 manifest 缺少签名或本机没有内置公钥
        ONLINE_SIGNATURE_INVALID, // 签名验不过
        NOT_ONLINE_MANIFEST,      // 本地安装却拿到网络 manifest（缺签名）
        ONLINE_NOT_SUPPORTED,     // 第一阶段不联网下载（验签通过后才会到这里）
        IO                        // 磁盘/流错误
    }

    public final Code code;

    public RuntimeManifestException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public RuntimeManifestException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    /** 安全类错误不重试（可能被篡改/配置错误），仅 IO 类可重试。 */
    public boolean retryable() {
        return code == Code.IO;
    }
}
