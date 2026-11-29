package com.happycola233.bilitools.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateRepositoryDigestTest {
    @Test
    fun parseSha256Digest_readsGitHubAssetDigest() {
        val hex = "7a7b5c3faa78b181f7c78efd70c8021015769afc8b7ddd3831efe26e569038cd"

        assertEquals(hex, UpdateRepository.parseSha256Digest("sha256:$hex"))
        assertEquals(hex, UpdateRepository.parseSha256Digest("SHA256:${hex.uppercase()}"))
    }

    @Test
    fun parseSha256Digest_skipsMissingOrMalformedDigest() {
        assertNull(UpdateRepository.parseSha256Digest(null))
        assertNull(UpdateRepository.parseSha256Digest("md5:590236625a51145650fad9cac096eb9b"))
        assertNull(UpdateRepository.parseSha256Digest("sha256:abc"))
    }
}
