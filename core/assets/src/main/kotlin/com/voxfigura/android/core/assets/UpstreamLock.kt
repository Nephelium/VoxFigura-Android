package com.voxfigura.android.core.assets

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class UpstreamLockManifest(
    val schema: String,
    @SerialName("upstream_commit") val upstreamCommit: String,
    val mirrors: List<String>,
    val bundled: List<BundledAssetSpec>,
    val ondemand: List<OndemandAssetSpec>,
    @SerialName("generated_bundles") val generatedBundles: List<GeneratedBundleSpec> = emptyList(),
)

@Serializable
data class BundledAssetSpec(
    val id: String,
    val category: String,
    val tier: String,
    @SerialName("upstream_rel") val upstreamRel: String,
    @SerialName("upstream_sha256") val upstreamSha256: String,
    @SerialName("upstream_bytes") val upstreamBytes: Long,
    @SerialName("target_rel") val targetRel: String,
    @SerialName("compress_gz") val compressGz: Boolean = false,
    val license: String,
    @SerialName("target_bytes") val targetBytes: Long = 0L,
    @SerialName("target_sha256") val targetSha256: String = "",
)

@Serializable
data class OndemandAssetSpec(
    val id: String,
    @SerialName("pack_id") val packId: String,
    val tier: String,
    @SerialName("official_name") val officialName: String,
    @SerialName("zh_name") val zhName: String,
    val bytes: Long,
    val sha256: String,
    @SerialName("mirror_rel") val mirrorRel: String,
    @SerialName("upstream_bundle_rel") val upstreamBundleRel: String = "",
    @SerialName("bundled_in_offline_full") val bundledInOfflineFull: Boolean = false,
    val license: String,
)

@Serializable
data class GeneratedBundleSpec(
    val id: String,
    @SerialName("target_rel") val targetRel: String,
    @SerialName("target_bytes") val targetBytes: Long,
    @SerialName("target_sha256") val targetSha256: String,
)

object UpstreamLockParser {
    private val json = Json { ignoreUnknownKeys = true }

    private fun validateRelativeId(value: String, allowSlashes: Boolean, field: String) {
        require(value.isNotBlank()) { "$field must not be blank" }
        require(!value.startsWith("/") && !value.contains("\\") && !value.contains("..")) {
            "Unsafe relative path in $field: $value"
        }
        if (!allowSlashes) {
            require(!value.contains('/')) { "$field must be a flat filename: $value" }
        }
    }

    fun parse(rawJson: String): UpstreamLockManifest {
        val parsed = json.decodeFromString<UpstreamLockManifest>(rawJson)
        require(parsed.schema == "voxfigura_android_upstream_lock_v1") {
            "Unsupported upstream-lock schema: ${parsed.schema}"
        }
        parsed.ondemand.forEach { spec ->
            validateRelativeId(spec.id, allowSlashes = false, field = "ondemand.id")
            validateRelativeId(spec.mirrorRel, allowSlashes = true, field = "ondemand.mirror_rel")
            require(spec.sha256.length == 64) { "Invalid sha256 length for ${spec.id}" }
        }
        return parsed
    }
}
