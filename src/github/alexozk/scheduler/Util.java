/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package github.alexozk.scheduler;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonPrimitive;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * Small helpers used by the JSON debugging output.
 *
 * @author alexo
 */
public class Util {

    /**
     * Creates a {@code Util}. All members are static; there is no need to
     * instantiate this class.
     */
    public Util() {
    }

    /**
     * Converts a date to a JSON string in the local time zone, using the
     * pattern {@code yyyy-MM-dd'T'HH:mm:ss.SSS}.
     *
     * @param date the date to convert, may be {@code null}
     * @return a JSON string primitive, or {@link JsonNull#INSTANCE} when
     * {@code date} is {@code null}
     */
    public static JsonElement toJson(Date date) {
        if (date == null) {
            return JsonNull.INSTANCE;
        }
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS");
        return new JsonPrimitive(sdf.format(date));
    }
}
