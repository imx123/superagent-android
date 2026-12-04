package superagent.android.phone

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import superagent.android.node.PhoneLanAccess
import superagent.android.nativecapability.PhoneSourceRules

class PhoneTrialContractTest {
    @Test fun crossLanguageSigningFixture(){
        val raw=javaClass.classLoader!!.getResourceAsStream("phone-task-v1.json")!!.bufferedReader().use { it.readText() }
        val fixture=Json.parseToJsonElement(raw).jsonObject
        val a=fixture.getValue("values").jsonArray.map{it.jsonPrimitive.content}
        val s=PhoneCanonical.input(a[2],a[3],a[4],a[5],a[6],a[7].toLong(),a[8])
        assertEquals(fixture.string("canonical"),s)
        assertEquals(fixture.string("sha256"),MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString(""){"%02x".format(it)})
    }
    @Test fun directLanIsNotOverlayAndNotDnsResolution(){
        for(host in listOf("192.168.1.8","10.0.0.1","desk.local","[fd00::f]"))assertTrue(PhoneLanAccess.knownDirectLan("https://"+host))
        for(host in listOf("100.80.2.4","node.example","8.8.8.8","127.0.0.1"))assertFalse(PhoneLanAccess.knownDirectLan("https://"+host))
    }
    @Test fun calendarDisplayDoesNotMoveAllDayTo0800OrLeakSensitiveTitle(){
        assertEquals("1970-01-01（全天）",PhoneSourceRules.allDayUtcRange(0,86400000))
        assertEquals("1970-01-01 – 1970-01-02（全天）",PhoneSourceRules.allDayUtcRange(0,172800000))
        assertEquals("MAT2040 复习",PhoneSourceRules.calendarTitle("MAT2040 复习"))
        assertEquals("（标题已隐藏）",PhoneSourceRules.calendarTitle("验证码 432109"))
    }
    @Test fun privateTitlesExcluded(){
        for(t in listOf("OTP 123456","请查询验证码","payment token", "https://private.test", "a@b.c","密码已更新"))assertNull(PhoneSourceRules.publicTitle(t))
        assertEquals("排练提醒",PhoneSourceRules.publicTitle("排练提醒"))
    }
}
