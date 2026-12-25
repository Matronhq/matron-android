package chat.matron.android.models

import kotlinx.serialization.Serializable

@Serializable
data class UserSession(
    val userID: String,
    val deviceID: String,
    val homeserverURL: String,
    val accessToken: String,
    val refreshToken: String? = null,
)
