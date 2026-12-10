package com.eddyizm.tempus.subsonic.models

import com.eddyizm.tempus.subsonic.base.ApiResponse
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class SonicMatchTest {

    @Test
    fun deserializesSonicMatchArrayFromApiResponse() {
        val json = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "sonicMatch": [
                  {
                    "similarity": 0.94,
                    "entry": {
                      "id": "track-2",
                      "title": "Similar Track",
                      "artist": "Artist A",
                      "artistId": "artist-1"
                    }
                  },
                  {
                    "similarity": 0.81,
                    "entry": {
                      "id": "track-3",
                      "title": "Second Track"
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        val response = Gson().fromJson(json, ApiResponse::class.java)
        val matches = response.subsonicResponse.sonicMatch

        assertNotNull(matches)
        assertEquals(2, matches!!.size)
        assertEquals(0.94, matches[0].similarity!!, 1e-6)
        assertEquals("track-2", matches[0].entry?.id)
        assertEquals("Similar Track", matches[0].entry?.title)
        assertEquals(0.81, matches[1].similarity!!, 1e-6)
        assertEquals("track-3", matches[1].entry?.id)
    }
}
