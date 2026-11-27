/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.proify.lyricon.localprovider.xposed

import io.github.proify.lyricon.localprovider.model.ProviderLyrics

interface DownloadCallback {
    fun onDownloadFinished(response: List<ProviderLyrics>)
    fun onDownloadFailed(e: Exception)

    /**
     * 云端搜索在“除最后一个来源外都已返回”时先交付一次；最后一个来源返回后
     * 如果结果更好，还会再调用一次 [onDownloadFinished]。
     */
    fun onDownloadProvisional(response: List<ProviderLyrics>) {}
}

internal interface NeutronDownloadCallback : DownloadCallback {
    fun onBridgeTtml(ttml: String?)
}
