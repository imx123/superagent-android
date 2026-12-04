package superagent.android.local.interactive

import android.content.Context
import superagent.android.worker.AndroidWorkerModelRoute
import superagent.android.worker.AndroidWorkerModelRouteMeta
import superagent.android.worker.AndroidWorkerModelRouteValidator
import superagent.android.worker.AndroidWorkerModelState
import superagent.android.worker.AndroidWorkerModelStore

/**
 * The store of the model of this device, as the settings of the screen see it.
 *
 * The gateway never returns the api key: the settings show the metadata of the route and
 * write a route, they never read a secret back.
 */
internal interface LocalTaskModelGateway {
    /** The state of the route of this device. */
    fun state(): AndroidWorkerModelState

    /** The metadata of the route, or null when there is none or it cannot be opened. */
    fun meta(): AndroidWorkerModelRouteMeta?

    /** Seals the route on this device. */
    fun save(route: AndroidWorkerModelRoute)
}

/** The store of the model of this app. */
internal class DeviceModelGateway(context: Context) : LocalTaskModelGateway {
    private val store = AndroidWorkerModelStore(context.applicationContext)

    override fun state(): AndroidWorkerModelState = store.inspect()

    override fun meta(): AndroidWorkerModelRouteMeta? = try {
        store.readMeta()
    } catch (failure: Exception) {
        null
    }

    override fun save(route: AndroidWorkerModelRoute) = store.write(route)
}

/**
 * The fields of the settings, without the api key.
 *
 * The key is typed into a password field and handed to the save as an argument; it is never a
 * field of this draft, never part of a state of the screen and never part of a message.
 */
internal data class LocalTaskModelDraft(
    val provider: String,
    val model: String,
    val baseUrl: String,
    val fingerprint: String,
)

/** The answer of a save. */
internal sealed interface LocalTaskModelSave {
    data class Saved(val message: String) : LocalTaskModelSave
    data class Refused(val message: String) : LocalTaskModelSave
}

/**
 * The validation of the settings of the model of this device.
 *
 * Every value passes the validator of the worker route, so the store only ever holds a route
 * the app can use. The endpoint of the model may not be the origin of the control plane,
 * because that would turn the model credential into a credential of the control plane.
 *
 * The save performs no network call: it seals the values on this device and nothing else.
 */
internal object LocalTaskModelSettings {

    /** Validates the typed fields and seals them, or refuses with a short reason. */
    fun save(
        draft: LocalTaskModelDraft,
        typedApiKey: String,
        gateway: LocalTaskModelGateway,
        isControlPlane: (String) -> Boolean,
    ): LocalTaskModelSave {
        if (draft.provider.isBlank()) {
            return LocalTaskModelSave.Refused("请填写提供方名称，例如 openai-compatible。")
        }
        val provider = AndroidWorkerModelRouteValidator.normalizeProvider(draft.provider)
            ?: return LocalTaskModelSave.Refused("提供方名称只能使用小写字母、数字、点、下划线和连字符。")

        if (draft.model.isBlank()) {
            return LocalTaskModelSave.Refused("请填写模型名称。")
        }
        val model = AndroidWorkerModelRouteValidator.normalizeModel(draft.model)
            ?: return LocalTaskModelSave.Refused("模型名称含有不可用的字符，请检查后重试。")

        if (draft.baseUrl.isBlank()) {
            return LocalTaskModelSave.Refused("请填写模型端点，例如 https://api.example.com/v1。")
        }
        val baseUrl = AndroidWorkerModelRouteValidator.normalizeBaseUrl(draft.baseUrl)
            ?: return LocalTaskModelSave.Refused("模型端点必须是 https 地址，且不能带账号、查询或片段。")
        if (isControlPlane(baseUrl)) {
            return LocalTaskModelSave.Refused("模型端点不能与控制面同源，请换一个地址。")
        }

        val typedFingerprint = draft.fingerprint.trim()
        val fingerprint = when {
            typedFingerprint.isEmpty() -> null
            else -> AndroidWorkerModelRouteValidator.normalizeFingerprint(typedFingerprint)
                ?: return LocalTaskModelSave.Refused("证书指纹必须是 64 位十六进制的 SHA-256 值。")
        }

        val apiKey = AndroidWorkerModelRouteValidator.normalizeApiKey(typedApiKey)
            ?: return LocalTaskModelSave.Refused(
                "请输入模型 API Key。已保存的密钥不会回显，更新设置时必须重新输入。",
            )

        return try {
            gateway.save(AndroidWorkerModelRoute(provider, model, baseUrl, apiKey, fingerprint))
            LocalTaskModelSave.Saved("模型设置已加密保存在本机。")
        } catch (failure: Exception) {
            // The cause may carry material of the sealed blob, so it is never shown.
            LocalTaskModelSave.Refused("模型设置保存失败，请稍后重试。")
        }
    }
}
