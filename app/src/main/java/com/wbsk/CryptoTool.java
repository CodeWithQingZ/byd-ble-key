package com.wbsk;

/**
 * 白盒 AES 工具 —— 对齐比亚迪林枢 App 的原厂 JNI 声明。
 *
 * 对应的原生库 libwbsk_crypto_tool.so（已随 APK 打包，**只依赖 libc/libdl/liblog**），
 * 导出符号：Java_com_wbsk_CryptoTool_aesEncryptByteArr / aesDecryptByteArr
 * 调用约定（服务器 Unicorn 实测）：x0=JNIEnv, x1=jclass, x2=byte[] data, x3=String key, x4=byte[] iv
 *
 * ⚠ 必须用 **static** 方法（x1 传 jclass）。这也是原厂的声明方式。
 * ⚠ 原库在加密前会**自动填充**到 16 字节整数倍（且填充字节是白盒域内的值），
 *   解密方向同样会做对应处理 —— 这正是我们用 JNI 直调、而不是自己实现白盒 AES 的原因：
 *   服务器上把白盒算法单独用 Python 复刻后与原生库**对不上**，只有原库才是权威。
 */
public final class CryptoTool {

    private static volatile boolean loaded = false;
    private static String loadError = "";

    private CryptoTool() {
    }

    /** 显式加载（首次调用自动触发；失败不抛，由调用方读 lastError）。 */
    public static synchronized void ensureLoaded() {
        if (loaded) return;
        try {
            System.loadLibrary("wbsk_crypto_tool");
            loaded = true;
            loadError = "";
        } catch (Throwable t) {
            loaded = false;
            loadError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    public static boolean isLoaded() {
        ensureLoaded();
        return loaded;
    }

    public static String lastError() {
        ensureLoaded();
        return loadError;
    }

    /** 白盒 AES 加密（data 长度任意，库内部填充）。key = 360 字符 hex 白盒密钥物料。 */
    public static native byte[] aesEncryptByteArr(byte[] data, String key, byte[] iv);

    /** 白盒 AES 解密（input 长度须为 16 的整数倍）。 */
    public static native byte[] aesDecryptByteArr(byte[] data, String key, byte[] iv);
}
