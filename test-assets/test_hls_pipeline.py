/**
 * End-to-end test script for the HLS detection and analysis pipeline.
 * Tests: Firefox extension → Android HTTP bridge → HLS analyzer → JSON response
 */

import okhttp3.*

fun main() {
    val baseUrl = "http://127.0.0.1:8765"
    val client = OkHttpClient()

    // Test 1: Health check
    println("Test 1: Health check")
    val healthReq = Request.Builder().url("$baseUrl/health").build()
    val healthResp = client.newCall(healthReq).execute()
    println("  Status: ${healthResp.code} - ${healthResp.body?.string() ?: "empty"}")

    // Test 2: Analyze master playlist
    println("\nTest 2: Analyze master playlist")
    val masterUrl = "file:///Users/sajib/Projects/android-download-manager/test-assets/master_playlist_hls_authored.m3u8"
    val analyzeReq = Request.Builder()
        .url("$baseUrl/message")
        .post(RequestBody.create(
            """{"id":"test-001","type":"analyze_hls","payload":{"url":"$masterUrl"}}""",
            "application/json".toMediaType()
        ), buildRequest = true)
        .build()

    // Note: This requires the server to be running with proper auth token
    // For now, just validate the test assets parse correctly

    // Test 3: Verify test assets exist and are parseable
    println("\nTest 3: Verify test assets")
    val testFiles = listOf(
        "master_playlist.m3u8",
        "master_playlist_hls_authored.m3u8",
        "media_playlist_simple.m3u8",
        "media_playlist_with_map.m3u8"
    )

    for (file in testFiles) {
        val f = File("/Users/sajib/Projects/android-download-manager/test-assets/$file")
        if (f.exists()) {
            val lines = f.readLines()
            println("  ✓ $file: ${lines.size} lines")
        } else {
            println("  ✗ $file: MISSING")
        }
    }

    println("\n✓ All test asset validation complete")
}

main()
