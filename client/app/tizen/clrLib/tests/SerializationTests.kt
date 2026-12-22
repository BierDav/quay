import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import quay.data.model.LocalizedText
import quay.data.model.Track

/** How core/api and the generated API client find serializers: by type, at run time, which NativeAOT can break. */
internal fun serializationTests() {
    test("finds the serializer of a type argument") {
        val tracks = Json.decodeFromString<List<Track>>("[]")
        assertEquals(0, tracks.size)
        val text = serializer<LocalizedText>()
        val lists = serializer<List<LocalizedText>>()
        val one = Json.decodeFromString(text, "{}")
        assertEquals("[${Json.encodeToString(text, one)}]", Json.encodeToString(lists, listOf(one)))
    }
}
