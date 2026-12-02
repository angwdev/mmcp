package net.angw.mmcp.server;

import io.modelcontextprotocol.util.McpUriTemplateManager;
import io.modelcontextprotocol.util.McpUriTemplateManagerFactory;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * URI templates with RFC 6570 reserved expansion: {@code {+var}} matches across '/', {@code {var}} within one
 * segment. The SDK's default matcher has only the second kind, and docs pages have paths like
 * {@code commands/narrate}.
 */
final class UriTemplates implements McpUriTemplateManagerFactory {
    private static final Pattern VAR = Pattern.compile("\\{(\\+?)([A-Za-z0-9_]+)}");

    @Override
    public McpUriTemplateManager create(String template) {
        return new Manager(template);
    }

    static final class Manager implements McpUriTemplateManager {
        private final String template;
        private final List<String> names = new ArrayList<>();
        private final Pattern pattern;

        Manager(String template) {
            this.template = template;
            StringBuilder re = new StringBuilder("^");
            Matcher m = VAR.matcher(template);
            int last = 0;
            while (m.find()) {
                re.append(Pattern.quote(template.substring(last, m.start())));
                re.append(m.group(1).isEmpty() ? "([^/]+)" : "(.+)");
                names.add(m.group(2));
                last = m.end();
            }
            re.append(Pattern.quote(template.substring(last))).append('$');
            this.pattern = Pattern.compile(re.toString());
        }

        @Override
        public List<String> getVariableNames() {
            return List.copyOf(names);
        }

        @Override
        public Map<String, String> extractVariableValues(String uri) {
            Map<String, String> out = new LinkedHashMap<>();
            if (uri == null) return out;
            Matcher m = pattern.matcher(uri);
            if (!m.matches()) return out;
            for (int i = 0; i < names.size(); i++) out.put(names.get(i), m.group(i + 1));
            return out;
        }

        @Override
        public boolean matches(String uri) {
            return uri != null && (names.isEmpty() ? uri.equals(template) : pattern.matcher(uri).matches());
        }

        @Override
        public boolean isUriTemplate(String uri) {
            return uri != null && VAR.matcher(uri).find();
        }
    }
}
