import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.time.Instant;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared validation and request policy for public GitHub API calls. */
final class GithubRequests {
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final String PARAMETER_NAME = "[!#$%&'*+.^_`|~0-9A-Za-z-]+";
    private static final String PARAMETER_VALUE = "\"(?:[^\"\\\\]|\\\\.)*\"|[^\\s;,]+";
    private static final Pattern PARAMETER = Pattern.compile(
            "\\s*;\\s*(" + PARAMETER_NAME + ")\\s*=\\s*(" + PARAMETER_VALUE + ")");
    private static final Pattern LINK = Pattern.compile(
            "<([^>]+)>((?:" + PARAMETER.pattern() + ")*)");

    private GithubRequests() {}

    static String username(String input) {
        if (input == null) {
            throw new IllegalArgumentException("Please provide a GitHub username.");
        }
        String value = input.trim();
        if (!value.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?")
                || value.contains("--")) {
            throw new IllegalArgumentException(
                    "Use a GitHub username of 1–39 letters, digits or single hyphens; "
                    + "it must start and end with a letter or digit.");
        }
        return value;
    }

    static HttpClient client() {
        return HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    static HttpRequest get(String url) {
        return get(url, null);
    }

    static HttpRequest get(String url, String token) {
        HttpRequest.Builder request = HttpRequest.newBuilder(githubApiUri(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "github-user-activity-cli");

        String cleanToken = token(token);
        if (cleanToken != null) {
            request.header("Authorization", "Bearer " + cleanToken);
        }

        return request.GET().build();
    }

    static String token(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }

        String value = input.strip();
        if (value.length() > 255
                || value.chars().anyMatch(character ->
                        character <= 32 || character >= 127)) {
            throw new IllegalArgumentException(
                    "GITHUB_TOKEN must contain 1–255 printable ASCII characters without spaces.");
        }
        return value;
    }

    static String nextPage(HttpHeaders headers) {
        for (String header : headers.allValues("Link")) {
            Matcher links = LINK.matcher(header);
            while (links.find()) {
                Matcher parameters = PARAMETER.matcher(links.group(2));
                while (parameters.find()) {
                    if (!"rel".equalsIgnoreCase(parameters.group(1))) continue;
                    String relations = parameters.group(2);
                    if (relations.startsWith("\"")) {
                        relations = relations.substring(1, relations.length() - 1);
                    }
                    for (String relation : relations.split("\\s+")) {
                        if ("next".equals(relation)) {
                            return githubApiUri(links.group(1)).toString();
                        }
                    }
                }
            }
        }
        return null;
    }

    private static URI githubApiUri(String url) {
        final URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(
                    "GitHub API URL is invalid.", exception);
        }

        boolean validPort = uri.getPort() == -1 || uri.getPort() == 443;
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || !"api.github.com".equalsIgnoreCase(uri.getHost())
                || uri.getUserInfo() != null
                || !validPort
                || uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "GitHub API URL must use the trusted https://api.github.com origin.");
        }
        return uri;
    }

    static boolean isRateLimited(int statusCode, HttpHeaders headers) {
        if (statusCode == 429) {
            return true;
        }
        if (statusCode != 403) {
            return false;
        }

        // GitHub also uses 403 for ordinary authorization failures. Treat it as
        // throttling only when the response carries primary- or secondary-limit
        // evidence, so users do not receive misleading retry advice.
        String remaining = headers.firstValue("X-RateLimit-Remaining").orElse("");
        String retryAfter = headers.firstValue("Retry-After").orElse(null);
        return "0".equals(remaining.trim())
                || nonNegativeLong(retryAfter) != null
                || httpDate(retryAfter) != null;
    }

    static String rateLimitMessage(HttpHeaders headers) {
        Long retryAfterSeconds = nonNegativeLong(headers.firstValue("Retry-After").orElse(null));
        if (retryAfterSeconds != null) {
            return "GitHub API rate limit reached. Please try again in "
                    + retryAfterSeconds + (retryAfterSeconds == 1 ? " second." : " seconds.");
        }

        Instant retryAfterDate = httpDate(
                headers.firstValue("Retry-After").orElse(null));
        if (retryAfterDate != null) {
            return "GitHub API rate limit reached. Please try again after "
                    + retryAfterDate + ".";
        }

        Long resetEpochSeconds =
                nonNegativeLong(headers.firstValue("X-RateLimit-Reset").orElse(null));
        // Header integers may fit in long while exceeding Instant's range.
        // Ignore unusable reset hints so diagnostics cannot crash the CLI.
        if (resetEpochSeconds != null
                && resetEpochSeconds <= Instant.MAX.getEpochSecond()) {
            return "GitHub API rate limit reached. Please try again after "
                    + Instant.ofEpochSecond(resetEpochSeconds) + ".";
        }

        return "GitHub API rate limit reached. Please try again later.";
    }

    private static Long nonNegativeLong(String value) {
        if (value == null || !value.matches("[0-9]+")) {
            return null;
        }
        try {
            long parsed = Long.parseLong(value);
            return parsed >= 0 ? parsed : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static Instant httpDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return ZonedDateTime.parse(
                    value.strip(),
                    DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeParseException exception) {
            return null;
        }
    }
}
