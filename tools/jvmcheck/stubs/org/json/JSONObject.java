package org.json;
import java.util.LinkedHashMap;
public class JSONObject {
    final LinkedHashMap<String, Object> map = new LinkedHashMap<>();
    public JSONObject() {}
    public JSONObject(String s) throws JSONException { throw new JSONException("stub: parsing unsupported"); }
    public JSONObject put(String k, Object v) { map.put(k, v); return this; }
    public JSONObject put(String k, double v) { map.put(k, v); return this; }
    public JSONObject put(String k, long v) { map.put(k, v); return this; }
    public JSONObject put(String k, int v) { map.put(k, v); return this; }
    public JSONObject put(String k, boolean v) { map.put(k, v); return this; }
    public Object opt(String k) { return map.get(k); }
    public boolean has(String k) { return map.containsKey(k); }
    public double optDouble(String k, double fb) { Object o = opt(k); return o instanceof Number ? ((Number) o).doubleValue() : fb; }
    public double optDouble(String k) { return optDouble(k, Double.NaN); }
    public int optInt(String k, int fb) { Object o = opt(k); return o instanceof Number ? ((Number) o).intValue() : fb; }
    public int optInt(String k) { return optInt(k, 0); }
    public long optLong(String k, long fb) { Object o = opt(k); return o instanceof Number ? ((Number) o).longValue() : fb; }
    public long optLong(String k) { return optLong(k, 0L); }
    public boolean optBoolean(String k, boolean fb) { Object o = opt(k); return o instanceof Boolean ? (Boolean) o : fb; }
    public boolean optBoolean(String k) { return optBoolean(k, false); }
    public String optString(String k, String fb) { Object o = opt(k); return o != null ? o.toString() : fb; }
    public String optString(String k) { return optString(k, ""); }
    public JSONArray optJSONArray(String k) { Object o = opt(k); return o instanceof JSONArray ? (JSONArray) o : null; }
    public JSONObject optJSONObject(String k) { Object o = opt(k); return o instanceof JSONObject ? (JSONObject) o : null; }
    @Override public String toString() { return map.toString(); }
}
