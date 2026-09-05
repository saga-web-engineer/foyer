package io.github.sagawebengineer.foyer.ktor

import io.ktor.serialization.WebsocketContentConverter
import io.ktor.util.reflect.TypeInfo
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.nio.charset.Charset

/**
 * Passes text frames through as String.
 *
 * Its existence is the proof that foyer-ktor does not depend on kotlinx-serialization.
 */
class PlainTextConverter : WebsocketContentConverter {
    override suspend fun serialize(
        charset: Charset,
        typeInfo: TypeInfo,
        value: Any?,
    ): Frame = Frame.Text(value.toString())

    override suspend fun deserialize(
        charset: Charset,
        typeInfo: TypeInfo,
        content: Frame,
    ): Any {
        require(content is Frame.Text) { "not a text frame" }
        val text = content.readText()
        require(text.isNotEmpty()) { "cannot decode an empty frame" }
        return text
    }

    override fun isApplicable(frame: Frame): Boolean = frame is Frame.Text
}
