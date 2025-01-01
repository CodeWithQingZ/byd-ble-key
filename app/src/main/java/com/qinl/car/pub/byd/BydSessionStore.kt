package com.qinl.car.pub.byd

import com.qinl.car.pub.CredentialManager

/**
 * 登录会话的**本机加密持久化**。
 *
 * ## 为什么能直接复用 CredentialManager
 * 它底层是 `EncryptedSharedPreferences` + Android Keystore（AES-256-GCM），
 * 且已经存了比亚迪账号/密码 —— 令牌和账号是同一密级的凭据，放一起最合理。
 * 死命令三「不许留明文账密」天然满足：磁盘上只有密文。
 *
 * ## ★ 保存的是令牌，不是密码
 * 只落 `userId / signToken / encryToken / superId / createdAt`。
 * 密码永远只从 [CredentialManager] 现读，不在这里复制一份。
 *
 * ## 过期策略
 * TTL 12 小时（与原版 `session_ttl` 一致）。过期只是"建议重登"，
 * 真正失效仍以云端返回 1002/1005/1010 为准 —— 见 [BydException.isSessionExpired]。
 */
object BydSessionStore {

    private const val K_USER_ID = "byd_session_user_id"
    private const val K_SIGN_TOKEN = "byd_session_sign_token"
    private const val K_ENCRY_TOKEN = "byd_session_encry_token"
    private const val K_SUPER_ID = "byd_session_super_id"
    private const val K_CREATED_AT = "byd_session_created_at"

    fun save(session: BydSession) {
        CredentialManager.put(K_USER_ID, session.userId)
        CredentialManager.put(K_SIGN_TOKEN, session.signToken)
        CredentialManager.put(K_ENCRY_TOKEN, session.encryToken)
        CredentialManager.put(K_SUPER_ID, session.superId.orEmpty())
        CredentialManager.put(K_CREATED_AT, session.createdAtMs.toString())
    }

    /** 读回会话；令牌不全或存储不可用 → null（调用方应重新登录）。 */
    fun load(): BydSession? {
        val userId = CredentialManager.get(K_USER_ID).trim()
        val signToken = CredentialManager.get(K_SIGN_TOKEN).trim()
        val encryToken = CredentialManager.get(K_ENCRY_TOKEN).trim()
        if (userId.isEmpty() || signToken.isEmpty() || encryToken.isEmpty()) return null
        val superId = CredentialManager.get(K_SUPER_ID).trim().ifEmpty { null }
        val createdAt = CredentialManager.get(K_CREATED_AT).trim().toLongOrNull()
            ?: System.currentTimeMillis()
        return BydSession(
            userId = userId,
            signToken = signToken,
            encryToken = encryToken,
            superId = superId,
            createdAtMs = createdAt,
        )
    }

    /** 有可用（未过期）会话？ */
    fun hasValid(): Boolean = load()?.let { !it.isExpired } ?: false

    fun clear() {
        CredentialManager.put(K_USER_ID, "")
        CredentialManager.put(K_SIGN_TOKEN, "")
        CredentialManager.put(K_ENCRY_TOKEN, "")
        CredentialManager.put(K_SUPER_ID, "")
        CredentialManager.put(K_CREATED_AT, "")
    }
}
