package org.json;
import java.util.ArrayList;
public class JSONArray {
    final ArrayList<Object> list = new ArrayList<>();
    public int length() { return list.size(); }
    public JSONArray put(Object v) { list.add(v); return this; }
    public JSONArray put(double v) { list.add(v); return this; }
    public JSONArray put(long v) { list.add(v); return this; }
    public JSONArray put(int v) { list.add(v); return this; }
    public JSONArray put(boolean v) { list.add(v); return this; }
    public Object opt(int i) { return i >= 0 && i < list.size() ? list.get(i) : null; }
    public double optDouble(int i, double fb) { Object o = opt(i); return o instanceof Number ? ((Number) o).doubleValue() : fb; }
    public double optDouble(int i) { return optDouble(i, Double.NaN); }
    public JSONArray optJSONArray(int i) { Object o = opt(i); return o instanceof JSONArray ? (JSONArray) o : null; }
    public JSONObject optJSONObject(int i) { Object o = opt(i); return o instanceof JSONObject ? (JSONObject) o : null; }
}
