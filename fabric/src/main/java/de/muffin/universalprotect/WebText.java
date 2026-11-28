package de.muffin.universalprotect;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Turns a plain status line into chat markup: text is escaped, web addresses become clickable. */
public final class WebText {
    private WebText() {}

    private static final Pattern URL = Pattern.compile("https?://[A-Za-z0-9._:/#?=&%~+-]+");

    public static String mini(String line) {
        if (line == null) return "";
        Matcher m = URL.matcher(line);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        while (m.find()) {
            String u = m.group();
            int end = m.end();
            while (u.endsWith(".")) { u = u.substring(0, u.length() - 1); end--; }
            sb.append(Msg.esc(line.substring(last, m.start())));
            sb.append("<click:open_url:'").append(u).append("'><aqua>").append(Msg.esc(u)).append("</aqua></click>");
            last = end;
        }
        sb.append(Msg.esc(line.substring(last)));
        return sb.toString();
    }
}
