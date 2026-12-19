package travel;

import com.google.gson.*;
import java.util.*;

final class Json {
    static final Gson JSON = new GsonBuilder().serializeNulls().setStrictness(Strictness.STRICT).create();

    static JsonObject obj(Object... pairs) {
        JsonObject result = new JsonObject();
        for (int i=0; i<pairs.length; i+=2)
            result.add((String)pairs[i], JSON.toJsonTree(pairs[i+1]));
        return result;
    }

    static String str(JsonObject o, String key) {
        JsonElement value = o.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString().strip() : "";
    }

    static String required(JsonObject o, String key) {
        if (str(o,key).isEmpty() || !o.getAsJsonPrimitive(key).isString())
            throw new IllegalArgumentException("请填写 " + key);
        return str(o,key);
    }

    static List<JsonObject> rows(JsonObject o, String key) {
        List<JsonObject> result = new ArrayList<>();
        if (o.has(key) && o.get(key).isJsonArray())
            for (JsonElement e : o.getAsJsonArray(key)) if (e.isJsonObject()) result.add(e.getAsJsonObject());
        return result;
    }

    static List<String> strings(JsonObject o, String key) {
        List<String> result = new ArrayList<>();
        if (o.has(key) && o.get(key).isJsonArray())
            for (JsonElement e : o.getAsJsonArray(key))
                if (e.isJsonPrimitive() && !e.getAsString().isBlank()) result.add(e.getAsString().strip());
        return result;
    }

    static int number(JsonObject o, String key, int fallback) {
        try { return Integer.parseInt(str(o,key)); }
        catch (NumberFormatException ignored) { return fallback; }
    }
}
