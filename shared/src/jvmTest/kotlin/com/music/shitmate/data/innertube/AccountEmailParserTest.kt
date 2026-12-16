package com.music.shitmate.data.innertube

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AccountEmailParserTest {

    @Test
    fun parseAccount_fallsBackToHandleWhileParseGoogleEmailSkipsHandles() {
        val handleOnlyMenu = Json.parseToJsonElement(
            """
            {
              "actions": [{
                "openPopupAction": {
                  "popup": {
                    "multiPageMenuRenderer": {
                      "header": {
                        "activeAccountHeaderRenderer": {
                          "accountName": { "runs": [{ "text": "Shibam" }] },
                          "channelHandle": { "runs": [{ "text": "@shibam_music" }] }
                        }
                      }
                    }
                  }
                }
              }]
            }
            """.trimIndent(),
        )

        val account = InnertubeParser.parseAccount(handleOnlyMenu)
        assertEquals("Shibam", account?.name)
        assertEquals("@shibam_music", account?.email)
        assertNull(InnertubeParser.parseGoogleEmail(handleOnlyMenu))
    }

    @Test
    fun parseGoogleEmail_extractsRealGmailFromSwitcherResponse() {
        val switcher = Json.parseToJsonElement(
            """
            {
              "data": {
                "actions": [{
                  "openPopupAction": {
                    "popup": {
                      "multiPageMenuRenderer": {
                        "sections": [{
                          "accountSectionListRenderer": {
                            "header": {
                              "googleAccountHeaderRenderer": {
                                "name": { "runs": [{ "text": "Shibam" }] },
                                "email": { "runs": [{ "text": "Dustuscs@Gmail.com" }] }
                              }
                            }
                          }
                        }]
                      }
                    }
                  }
                }]
              }
            }
            """.trimIndent(),
        )

        assertEquals("dustuscs@gmail.com", InnertubeParser.parseGoogleEmail(switcher))
    }
}
