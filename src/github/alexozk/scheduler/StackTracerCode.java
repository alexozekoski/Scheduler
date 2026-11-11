/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package github.alexozk.scheduler;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * A serializable copy of one {@link StackTraceElement}, used by the JSON
 * debugging output ({@link Scheduler#toJson()}, {@link ThreadInfo#toJson()})
 * and by {@link Debugger}.
 *
 * @author alexo
 */
public class StackTracerCode {

    /**
     * Source file name, or {@code null} if unknown.
     */
    public String file;

    /**
     * Line number, or a negative value if unknown.
     */
    public int line;

    /**
     * Method name.
     */
    public String method;

    /**
     * Fully qualified class name.
     */
    public String className;

    /**
     * Creates an empty frame; fill the public fields manually.
     */
    public StackTracerCode() {
    }

    /**
     * Copies a stack trace element.
     *
     * @param element the element to copy
     */
    public StackTracerCode(StackTraceElement element) {
        file = element.getFileName();
        line = element.getLineNumber();
        method = element.getMethodName();
        className = element.getClassName();
    }

    /**
     * Reads a frame from JSON, such as the output of {@link #toJson()}. The
     * class name is read from {@code class} (or {@code className}, for older
     * data). Missing or {@code null} values become {@code null}, and a missing
     * line becomes -1.
     *
     * @param data the JSON object to read
     */
    public StackTracerCode(JsonObject data) {
        file = getString(data, "file");
        JsonElement lineValue = data.get("line");
        line = lineValue == null || lineValue.isJsonNull() ? -1 : lineValue.getAsInt();
        method = getString(data, "method");
        className = data.has("class") ? getString(data, "class") : getString(data, "className");
    }

    /**
     * Reads an optional string value.
     *
     * @param data the JSON object
     * @param key the key to read
     * @return the value, or {@code null} if it is missing or JSON null
     */
    private static String getString(JsonObject data, String key) {
        JsonElement value = data.get(key);
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }

    /**
     * Converts this frame back to a {@link StackTraceElement}.
     *
     * @return a new stack trace element with the same values
     */
    public StackTraceElement getAsStackTracerElement() {
        return new StackTraceElement(className, method, file, line);
    }

    /**
     * Serializes this frame with the keys {@code file}, {@code line},
     * {@code method} and {@code class}.
     *
     * @return a new JSON object
     */
    public JsonObject toJson() {
        JsonObject data = new JsonObject();
        data.addProperty("file", file);
        data.addProperty("line", line);
        data.addProperty("method", method);
        data.addProperty("class", className);
        return data;
    }
}
