package com.qinl.car.pub

import com.qinl.car.pub.byd.BydCloud
import com.qinl.car.pub.byd.BydConfig
import com.qinl.car.pub.byd.DeviceProfile
import com.qinl.car.pub.byd.BydHttpUrlConnection
import org.junit.Test
import org.junit.Ignore

/**
 * MQTT 通路验证的第一步：用【我们 App 自己的登录实现】跑真账号。
 * 若这里成功而 pybyd_china 失败 ⇒ pybyd 实现有 bug；若同样 code=2 ⇒ 账号/IP 风控。
 *
 * ★ 3.26.179：@Ignore —— 真账号联网对拍只许手动触发（每次跑都会真实登录比亚迪云，
 *   离线/风控/设备指纹变化都会挂，把 assembleRelease 的测试链堵死）。
 */
@Ignore("真账号联网测试，只手动跑：gradle :app:testReleaseUnitTest --tests LiveLoginTest")
class LiveLoginTest {

    @Test
    fun liveLogin() {
        val config = BydConfig(
            username = "18394669603",
            password = "PIN_A1yysx",
            device = DeviceProfile(),
        )
        val http = BydHttpUrlConnection()
        val session = try {
            BydCloud.login(http, config)
        } catch (e: Exception) {
            println("LOGIN FAILED: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        println("LOGIN OK userId=${session.userId.take(6)}... signToken=${session.signToken.take(10)}...")
    }
}
