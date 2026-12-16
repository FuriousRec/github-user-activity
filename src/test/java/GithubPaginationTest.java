import java.net.http.HttpHeaders;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GithubPaginationTest {
    private static final String NEXT = "https://api.github.com/users/FuriousRec/events?page=2";
    private static HttpHeaders headers(String value) {
        return HttpHeaders.of(Map.of("Link", List.of(value)), (name, item) -> true);
    }

    @Test void findsNextRegardlessOfParameterOrderAndQuoting() {
        for (String suffix : List.of("; type=application/json; rel=\"next\"",
                "; title=\"later page\"; rel=next", "; rel=\"prev next\"; type=application/json",
                "; type=application/json; REL = \"next\"")) {
            assertEquals(NEXT, GithubRequests.nextPage(headers("<" + NEXT + ">" + suffix)));
        }
    }

    @Test void quotedMetadataCannotInventARelation() {
        assertNull(GithubRequests.nextPage(headers("<" + NEXT
                + ">; title=\"comma, semicolon; rel=next\"; rel=\"prev\"")));
        assertEquals(NEXT, GithubRequests.nextPage(headers("<" + NEXT
                + ">; title=\"comma, semicolon; rel=prev\"; rel=\"next\"")));
    }

    @Test void selectsNextAcrossLinksAndHeaderValues() {
        HttpHeaders links = HttpHeaders.of(Map.of("Link", List.of(
                "<https://api.github.com/previous>; rel=prev",
                "<https://api.github.com/last>; title=\"last, page\"; rel=last, <"
                        + NEXT + ">; type=application/json; rel=next")), (name, item) -> true);
        assertEquals(NEXT, GithubRequests.nextPage(links));
    }

    @Test void reorderedParametersStillEnforceTrustedOrigin() {
        for (String url : List.of("https://evil.example/page", "http://api.github.com/page",
                "https://token@api.github.com/page", "https://api.github.com:444/page")) {
            assertThrows(IllegalArgumentException.class, () -> GithubRequests.nextPage(
                    headers("<" + url + ">; type=application/json; rel=next")));
        }
    }
}
