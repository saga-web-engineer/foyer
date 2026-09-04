package io.github.sagawebengineer.foyer.ktor

import io.ktor.serialization.WebsocketContentConverter
import io.ktor.util.reflect.TypeInfo
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.nio.charset.Charset

/**
 * テキストフレームをそのまま String として扱う変換器。
 *
 * foyer-ktor が kotlinx-serialization に依存していないことを、テスト自身が証明するために使う。
 * 利用側が自前の変換器を差し込めるなら、ライブラリは直列化を持っていない。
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
        require(content is Frame.Text) { "テキストフレームではありません" }
        val text = content.readText()
        require(text.isNotEmpty()) { "空のフレームは解釈できません" }
        return text
    }

    override fun isApplicable(frame: Frame): Boolean = frame is Frame.Text
}
