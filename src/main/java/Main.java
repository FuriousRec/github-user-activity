import java.io.IOException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;//To connect with GITHUB
import java.net.http.HttpTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class Main {
        private static final int GITHUB_PAGE_SIZE = 100;

        // ANCHOR: Program Start
        public static void main(String[] commandLineArguments) {

                // ANCHOR: Username Validation
                if (commandLineArguments.length != 1
                                || commandLineArguments[0].isBlank()) {

                        printUsageInstructions();
                        return;
                }

                // ANCHOR: Username Input
                try {
                        String githubUsername = GithubRequests.username(commandLineArguments[0]);
                        String githubToken = GithubRequests.token(
                                        System.getenv("GITHUB_TOKEN"));

                        // ANCHOR: GitHub API URL
                        // We are constructing the GITHUB URL FOR the users page
                        String githubActivityUrl = "https://api.github.com/users/"
                                        + githubUsername
                                        + "/events?per_page="
                                        + GITHUB_PAGE_SIZE;
                        String githubRepositoriesUrl = "https://api.github.com/users/"
                                        + githubUsername
                                        + "/repos";
                        HttpClient githubHttpClient = GithubRequests.client();// the messenger

                        // ANCHOR: HTTP Request
                        HttpRequest githubActivityRequest = GithubRequests.get(
                                        githubActivityUrl,
                                        githubToken);

                        // ANCHOR: HTTP Response
                        HttpResponse<String> githubActivityResponse = githubHttpClient.send(
                                        githubActivityRequest,
                                        HttpResponse.BodyHandlers.ofString());

                        // ANCHOR: Console Output
                        System.out.println("GitHub username: " + githubUsername);
                        System.out.println("Request URL: " + githubActivityRequest.uri());
                        System.out.println("Request method: " + githubActivityRequest.method());
                        int responseStatusCode = githubActivityResponse.statusCode();

                        System.out.println("Response status code: " + responseStatusCode);

                        if (responseStatusCode == 200) {
                                displayResults(
                                                githubHttpClient,
                                                githubActivityResponse,
                                                githubRepositoriesUrl,
                                                githubUsername,
                                                githubToken);
                        }

                        else if (responseStatusCode == 401 && githubToken != null) {
                                System.out.println(
                                                "Error: GitHub rejected GITHUB_TOKEN. "
                                                                + "Check or remove the environment variable.");
                        }

                        else if (responseStatusCode == 404) {
                                System.out.println(
                                                "Error: GitHub user \""
                                                                + githubUsername
                                                                + "\" was not found.");
                        }

                        else if (GithubRequests.isRateLimited(
                                                responseStatusCode,
                                                githubActivityResponse.headers())) {
                                System.out.println("Error: " + GithubRequests.rateLimitMessage(
                                                githubActivityResponse.headers()));
                        }

                        else {
                                System.out.println(
                                                "Error: GitHub request failed with status code "
                                                                + responseStatusCode
                                                                + ".");
                        }
                } catch (IllegalArgumentException exception) {
                        System.out.println("Error: " + exception.getMessage());
                } catch (HttpTimeoutException exception) {
                        System.out.println("Error: GitHub request timed out. Please try again later.");
                } catch (IOException exception) {
                        System.out.println(
                                        "Error: Could not process the GitHub response.");
                        System.out.println("Details: " + exception.getMessage());
                } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        System.out.println("Error: The GitHub request was interrupted.");
                }
        }

        // A repository failure must not discard the activity response already fetched.
        // Interruption still propagates to main, which restores the interrupt flag.
        static void displayResults(
                        HttpClient client,
                        HttpResponse<String> activityResponse,
                        String repositoriesUrl,
                        String username,
                        String token) throws IOException, InterruptedException {
                try {
                        displayAllRepositories(client, repositoriesUrl, username, token);
                } catch (HttpTimeoutException exception) {
                        System.out.println("Could not load repositories: GitHub request timed out.");
                } catch (IOException exception) {
                        System.out.println("Could not load repositories: could not process the GitHub response.");
                } catch (IllegalArgumentException exception) {
                        System.out.println("Could not load repositories: " + exception.getMessage());
                }

                displayAllActivity(client, activityResponse, token);
        }

        // ANCHOR: Display All Recent GitHub Activity
        private static void displayAllActivity(
                        HttpClient githubHttpClient,
                        HttpResponse<String> firstResponse,
                        String githubToken)
                        throws IOException, InterruptedException {

                List<JsonNode> githubEvents = new ArrayList<>();
                boolean complete = false;
                try {
                        complete = loadActivityPages(githubHttpClient, firstResponse,
                                        githubToken, githubEvents);
                } catch (HttpTimeoutException exception) {
                        System.out.println("Could not load activity: GitHub request timed out.");
                } catch (IOException exception) {
                        System.out.println("Could not load activity: could not process the GitHub response.");
                } catch (IllegalArgumentException exception) {
                        System.out.println("Could not load activity: " + exception.getMessage());
                }
                // InterruptedException deliberately propagates: cancellation must
                // stop the run rather than render an apparently finished result.

                if (githubEvents.isEmpty()) {
                        if (complete) System.out.println("No recent public activity found.");
                        return;
                }

                System.out.println(complete ? "Recent public activity is available."
                                : "Partial recent public activity is available.");
                System.out.println(
                                (complete ? "Number of recent events: " : "Number of fetched events (incomplete): ")
                                                + githubEvents.size());

                for (JsonNode githubEvent : githubEvents) {
                        String eventCreatedAt = githubEvent
                                        .path("created_at")
                                        .asText("Unknown time");
                        String readableEventDescription =
                                        GithubEventFormatter.format(githubEvent);

                        System.out.println(
                                        eventCreatedAt
                                                        + " | "
                                                        + readableEventDescription);
                }
        }

        private static boolean loadActivityPages(
                        HttpClient githubHttpClient,
                        HttpResponse<String> firstResponse,
                        String githubToken,
                        List<JsonNode> githubEvents) throws IOException, InterruptedException {
                ObjectMapper jsonObjectMapper = new ObjectMapper();
                Set<String> seenEventIds = new HashSet<>();
                Set<String> visitedPages = new HashSet<>();
                HttpResponse<String> currentResponse = firstResponse;
                visitedPages.add(firstResponse.request().uri().toString());

                while (true) {
                        JsonNode page = jsonObjectMapper.readTree(
                                        currentResponse.body());
                        try {
                                GithubEventPages.appendUnique(
                                                page,
                                                githubEvents,
                                                seenEventIds);
                        } catch (IllegalArgumentException exception) {
                                System.out.println(
                                                "Could not load activity: GitHub returned an unexpected response.");
                                return false;
                        }

                        String nextActivityUrl = GithubRequests.nextPage(
                                        currentResponse.headers());
                        if (nextActivityUrl == null) {
                                return true;
                        }
                        if (!visitedPages.add(nextActivityUrl)) {
                                System.out.println(
                                                "Could not load activity: GitHub returned a pagination cycle.");
                                return false;
                        }

                        HttpRequest nextRequest = GithubRequests.get(
                                        nextActivityUrl,
                                        githubToken);
                        currentResponse = githubHttpClient.send(
                                        nextRequest,
                                        HttpResponse.BodyHandlers.ofString());

                        if (currentResponse.statusCode() == 401
                                        && githubToken != null) {
                                System.out.println(
                                                "Could not load activity: GitHub rejected GITHUB_TOKEN. "
                                                                + "Check or remove the environment variable.");
                                return false;
                        }
                        if (GithubRequests.isRateLimited(
                                        currentResponse.statusCode(),
                                        currentResponse.headers())) {
                                System.out.println(
                                                "Could not load activity: "
                                                                + GithubRequests.rateLimitMessage(
                                                                                currentResponse.headers()));
                                return false;
                        }
                        if (currentResponse.statusCode() != 200) {
                                System.out.println(
                                                "Could not load activity. Status code: "
                                                                + currentResponse.statusCode()
                                                                + ".");
                                return false;
                        }
                }

        }

        // ANCHOR: Display All GitHub Repositories
        private static void displayAllRepositories(
                        HttpClient githubHttpClient,
                        String githubRepositoriesUrl,
                        String githubUsername,
                        String githubToken)
                        throws IOException, InterruptedException {

                ObjectMapper jsonObjectMapper = new ObjectMapper();
                int repositoryCount = 0;
                String nextRepositoriesUrl = githubRepositoriesUrl
                                + "?per_page="
                                + GITHUB_PAGE_SIZE;
                Set<String> visitedPages = new HashSet<>();
                Set<String> seenRepositoryIds = new HashSet<>();

                System.out.println();
                System.out.println("Public repositories:");

                while (nextRepositoriesUrl != null) {
                        if (!visitedPages.add(nextRepositoriesUrl)) {
                                System.out.println(
                                                "Could not load repositories: GitHub returned a pagination cycle.");
                                return;
                        }

                        HttpRequest githubRepositoriesRequest = GithubRequests.get(
                                        nextRepositoriesUrl,
                                        githubToken);

                        HttpResponse<String> githubRepositoriesResponse = githubHttpClient.send(
                                        githubRepositoriesRequest,
                                        HttpResponse.BodyHandlers.ofString());

                        if (githubRepositoriesResponse.statusCode() == 401
                                        && githubToken != null) {
                                System.out.println(
                                                "Could not load repositories: GitHub rejected GITHUB_TOKEN. "
                                                                + "Check or remove the environment variable.");
                                return;
                        }

                        if (GithubRequests.isRateLimited(
                                        githubRepositoriesResponse.statusCode(),
                                        githubRepositoriesResponse.headers())) {
                                System.out.println(
                                                "Could not load repositories: "
                                                                + GithubRequests.rateLimitMessage(
                                                                                githubRepositoriesResponse.headers()));
                                return;
                        }

                        if (githubRepositoriesResponse.statusCode() != 200) {
                                System.out.println(
                                                "Could not load repositories for "
                                                                + githubUsername
                                                                + ". Status code: "
                                                                + githubRepositoriesResponse.statusCode()
                                                                + ".");
                                return;
                        }

                        JsonNode githubRepositories = jsonObjectMapper.readTree(
                                        githubRepositoriesResponse.body());

                        final List<JsonNode> uniqueRepositories;
                        try {
                                uniqueRepositories = GithubRepositoryPages.unique(
                                                githubRepositories,
                                                seenRepositoryIds);
                        } catch (IllegalArgumentException exception) {
                                System.out.println(
                                                "Could not load repositories: GitHub returned an unexpected response.");
                                return;
                        }

                        if (githubRepositories.isEmpty()) {
                                break;
                        }

                        // ANCHOR: Display Every GitHub Repository
                        for (JsonNode githubRepository : uniqueRepositories) {

                                String repositoryName = githubRepository
                                                .path("name")
                                                .asText("Unknown repository");

                                System.out.println("- " + repositoryName);
                                repositoryCount++;
                        }

                        nextRepositoriesUrl = GithubRequests.nextPage(
                                        githubRepositoriesResponse.headers());
                }

                if (repositoryCount == 0) {
                        System.out.println("No public repositories found.");
                } else {
                        System.out.println("Total public repositories: " + repositoryCount);
                }
        }

        // ANCHOR: Usage Instructions
        private static void printUsageInstructions() {
                System.out.println("Error: Please provide exactly one GitHub username.");
                System.out.println(
                                "Usage: mvn exec:java "
                                                + "\"-Dexec.mainClass=Main\" "
                                                + "\"-Dexec.args=<username>\"");
        }

}
