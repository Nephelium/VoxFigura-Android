package com.voxfigura.android

import com.voxfigura.android.core.domain.ModelPackId
import java.util.Locale

enum class AndroidUiLocale(val tag: String) {
    ZH_CN("zh-CN"),
    EN("en"),
    JA("ja"),
    ;

    fun pick(zh: String, en: String, ja: String): String = when (this) {
        ZH_CN -> zh
        EN -> en
        JA -> ja
    }

    companion object {
        fun fromTag(raw: String?): AndroidUiLocale {
            val cleaned = raw?.trim()?.lowercase(Locale.ROOT)?.replace('_', '-').orEmpty()
            return when {
                cleaned == "ja" || cleaned.startsWith("ja-") || cleaned == "jp" -> JA
                cleaned == "en" || cleaned.startsWith("en-") -> EN
                cleaned == "zh" || cleaned.startsWith("zh-") -> ZH_CN
                else -> ZH_CN
            }
        }

        fun fromSystemDefault(): AndroidUiLocale {
            val lang = Locale.getDefault().language.lowercase(Locale.ROOT)
            return when {
                lang.startsWith("zh") -> ZH_CN
                lang.startsWith("ja") -> JA
                lang.startsWith("en") -> EN
                else -> EN
            }
        }
    }
}

internal fun UpdateSourceMode.localizedLabel(locale: AndroidUiLocale): String = when (this) {
    UpdateSourceMode.AUTO -> locale.pick("自动分流", "Auto", "自動")
    UpdateSourceMode.SERVER -> locale.pick("官方服务器", "Official Server", "公式サーバー")
    UpdateSourceMode.GITHUB -> locale.pick("GitHub Releases", "GitHub Releases", "GitHub Releases")
}

internal fun ModelPackId.localizedTitle(locale: AndroidUiLocale): String = when (this) {
    ModelPackId.CORE_SYNTH -> locale.pick(titleZh, "Core Neural Synthesis Pack", "コア神経音声合成パック")
    ModelPackId.MIRROR_INVERSION -> locale.pick(titleZh, "Dynamic Vocal-Tract Inversion Pack", "声道動的逆推定パック")
    ModelPackId.DENOISE -> locale.pick(titleZh, "48 kHz High-Res Denoise Pack", "48 kHz 高精細ノイズ抑制パック")
    ModelPackId.VOICE_CLONE -> locale.pick(titleZh, "Speaker Voiceprint Encoder Pack", "話者声紋エンコーダーパック")
    ModelPackId.IPA_RECORDINGS -> locale.pick(titleZh, "IPA Reference Recordings Pack", "IPA 参照実録パック")
}

internal fun ModelPackId.localizedSubtitle(locale: AndroidUiLocale): String = when (this) {
    ModelPackId.CORE_SYNTH -> locale.pick(
        subtitleZh,
        "Text2Prosody + IPA2Tract + Tract2Area + Tract2Vox (4 models)",
        "Text2Prosody + IPA2Tract + Tract2Area + Tract2Vox（4 モデル）",
    )
    ModelPackId.MIRROR_INVERSION -> locale.pick(
        subtitleZh,
        "Vox2Tract-Lite + Vox2Align-Lite v2 (acoustic-to-tract inversion)",
        "Vox2Tract-Lite + Vox2Align-Lite v2（音声からの声道逆推定）",
    )
    ModelPackId.DENOISE -> locale.pick(
        subtitleZh,
        "DPDFNet2 48 kHz fricative-preserving speech denoiser",
        "DPDFNet2 48 kHz 摩擦音保護ノイズ抑制モデル",
    )
    ModelPackId.VOICE_CLONE -> locale.pick(
        subtitleZh,
        "Vox2Spk-Lite 512-d speaker timbre encoder (opt-in)",
        "Vox2Spk-Lite 512 次元話者音色エンコーダー（同意後有効）",
    )
    ModelPackId.IPA_RECORDINGS -> locale.pick(
        subtitleZh,
        "Curated IPA reference recordings and articulatory trajectories",
        "国際音声記号の実録音声および参照声道軌跡",
    )
}
