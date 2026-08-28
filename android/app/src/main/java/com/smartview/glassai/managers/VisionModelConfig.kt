package com.smartview.glassai.managers

/** Central policy for vision model defaults, migration, and user-facing API errors. */
object VisionModelConfig {
    private const val RETIRED_ALIBABA_FLASH = "qwen-vl-flash"

    fun resolve(savedModel: String?, provider: APIProvider): String {
        val normalized = savedModel?.trim().orEmpty()
        if (normalized.isEmpty()) return provider.defaultModel

        return if (provider == APIProvider.ALIBABA && normalized == RETIRED_ALIBABA_FLASH) {
            APIProvider.ALIBABA.defaultModel
        } else {
            normalized
        }
    }

    fun userFacingError(statusCode: Int, responseBody: String?): String {
        val body = responseBody.orEmpty()
        return when {
            statusCode == 404 || body.contains("model_not_found", ignoreCase = true) ->
                "当前视觉模型不可用或无权访问，请在“设置 → 视觉模型”中选择与当前区域匹配的模型。"
            statusCode == 401 -> "API Key 无效或已过期，请在设置中重新配置。"
            statusCode == 403 ->
                "当前 API Key 没有访问该模型的权限，请检查模型授权和服务区域。"
            else -> "视觉分析请求失败（HTTP $statusCode），请稍后重试。"
        }
    }
}
