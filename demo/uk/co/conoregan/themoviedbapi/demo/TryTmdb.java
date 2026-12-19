package uk.co.conoregan.themoviedbapi.demo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import uk.co.conoregan.themoviedbapi.TmdbApi;
import uk.co.conoregan.themoviedbapi.model.core.Movie;
import uk.co.conoregan.themoviedbapi.model.core.ResultsPage;
import uk.co.conoregan.themoviedbapi.model.core.TvSeries;
import uk.co.conoregan.themoviedbapi.model.core.responses.TmdbResponseException;
import uk.co.conoregan.themoviedbapi.tools.ApiUrl;
import uk.co.conoregan.themoviedbapi.tools.TmdbException;
import uk.co.conoregan.themoviedbapi.tools.TmdbHttpClient;
import uk.co.conoregan.themoviedbapi.tools.TmdbRequest;
import uk.co.conoregan.themoviedbapi.tools.TmdbRequestExecutor;
import uk.co.conoregan.themoviedbapi.tools.builders.discover.DiscoverMovieParamBuilder;
import uk.co.conoregan.themoviedbapi.tools.builders.discover.DiscoverTvParamBuilder;
import uk.co.conoregan.themoviedbapi.tools.sortby.DiscoverMovieSortBy;
import uk.co.conoregan.themoviedbapi.tools.sortby.DiscoverTvSortBy;

/**
 * Quick manual check of the TMDB client against the real API.
 * Reads the "API Read Access Token" from the TMDB_TOKEN environment variable.
 */
public class TryTmdb {
    private static final String ALTERNATE_API_BASE_URL = "https://api.tmdb.org/3/";

    /** How many result pages to fetch at most (20 results per page). TMDB itself never serves discover pages past 500. */
    private static final int MAX_PAGES = 500;

    /**
     * How many page requests can be in flight at once. With the rate limiter in place this only has to cover latency:
     * threads >= requests per second x latency (35 x ~0.4 s = 14). Extra threads just wait in the limiter.
     */
    private static final int CONCURRENT_REQUESTS = 16;

    /** Global cap on requests per second for every call made through {@code TmdbApi}; TMDB allows roughly 40-50. */
    private static final double REQUESTS_PER_SECOND = 35;

    /** Fetches one page of any results type (movies, TV series, ...). */
    @FunctionalInterface
    private interface PageFetcher<T> {
        ResultsPage<T> fetch(int page) throws TmdbException;
    }

    public static void main(String[] args) {
        String token = System.getenv("TMDB_TOKEN");
        if (token == null || token.isBlank()) {
            System.err.println("Set TMDB_TOKEN to your TMDB 'API Read Access Token' first.");
            System.exit(1);
        }

        // Some networks/ISPs reset TLS handshakes for "api.themoviedb.org" but not for TMDB's alternate API host
        // "api.tmdb.org". Use the library's default HTTP client, but point every request at the alternate host.
        // Every request also waits for a slot from one shared rate limiter, so all threads and endpoints together
        // stay under REQUESTS_PER_SECOND.
        TmdbHttpClient httpClient = new TmdbHttpClient(token);
        RateLimiter rateLimiter = new RateLimiter(REQUESTS_PER_SECOND);
        TmdbRequestExecutor executor = request -> {
            try {
                rateLimiter.acquire();
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TmdbException(e);
            }
            return httpClient.execute(new TmdbRequest(
                request.url().replace(ApiUrl.TMDB_API_BASE_URL, ALTERNATE_API_BASE_URL),
                request.requestType(),
                request.jsonBody()));
        };

        TmdbApi api = new TmdbApi(executor);
        try {
            // 1. Movies
            long start = System.nanoTime();
            List<Movie> movies = fetchAllPages("Movies since 2020, rating >= 7",
                page -> api.getDiscover().getMovie(movieFilters(page)));
            System.out.println("Fetched " + movies.size() + " movies in " + millisSince(start) + " ms:");
            for (Movie m : movies) {
                System.out.println("  - " + m.getTitle() + " (" + m.getReleaseDate() + ")  rating " + m.getVoteAverage());
            }

            // 2. TV series
            // start = System.nanoTime();
            // List<TvSeries> shows = fetchAllPages("TV series since 2020, rating >= 7",
            //     page -> api.getDiscover().getTv(tvFilters(page)));
            // System.out.println("Fetched " + shows.size() + " TV series in " + millisSince(start) + " ms:");
            // for (TvSeries s : shows) {
            //     System.out.println("  - " + s.getName() + " (" + s.getFirstAirDate() + ")  rating " + s.getVoteAverage());
            // }
        }
        catch (TmdbResponseException e) {
            System.err.println("TMDB rejected the request: " + e.getResponseCode() + " - " + e.getMessage());
            System.exit(2);
        }
        catch (TmdbException e) {
            System.err.println("Request failed: " + e.getMessage());
            System.exit(3);
        }
    }

    /**
     * The movie discover filters for one page. A new builder per page, because a builder is mutable and must not be
     * shared between threads.
     */
    private static DiscoverMovieParamBuilder movieFilters(int page) {
        return new DiscoverMovieParamBuilder()
            .primaryReleaseDateGte("2020-01-01")
            .voteAverageGte(7.0)
            .voteCountGte(500)
            .withOriginalLanguage("en")
            .includeAdult(true)
            .sortBy(DiscoverMovieSortBy.VOTE_AVERAGE_DESC)
            .language("en-US")
            .page(page);
    }

    /**
     * The TV series discover filters for one page. TV-only filters you could add:
     * {@code withNetworks(213)} (e.g. 213 = Netflix, 49 = HBO),
     * {@code withStatus(List.of(0, 3), true)} (0 Returning, 1 Planned, 2 In Production, 3 Ended, 4 Canceled, 5 Pilot),
     * {@code withType(List.of(4), true)} (0 Documentary, 1 News, 2 Miniseries, 3 Reality, 4 Scripted, 5 Talk Show, 6 Video).
     */
    private static DiscoverTvParamBuilder tvFilters(int page) {
        return new DiscoverTvParamBuilder()
            .firstAirDateGte("2020-01-01")
            .voteAverageGte(7.0)
            .voteCountGte(500)
            .withOriginalLanguage("en")
            .includeAdult(true)
            .sortBy(DiscoverTvSortBy.VOTE_AVERAGE_DESC)
            .language("en-US")
            .page(page);
    }

    /**
     * Fetches page 1 to learn how many pages there are, then pages 2..N concurrently on a small thread pool.
     * The results are combined in page order, so the sort order is kept.
     */
    private static <T> List<T> fetchAllPages(String label, PageFetcher<T> fetcher) throws TmdbException {
        ResultsPage<T> first = fetcher.fetch(1);
        int lastPage = Math.min(first.getTotalPages(), MAX_PAGES);
        System.out.println(label + ": " + first.getTotalResults() + " matches, " + first.getTotalPages()
            + " pages; fetching " + lastPage + " page(s), up to " + CONCURRENT_REQUESTS + " at a time, max "
            + REQUESTS_PER_SECOND + " requests/s");

        List<T> all = new ArrayList<>(first.getResults());
        if (lastPage <= 1) {
            return all;
        }

        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_REQUESTS);
        try {
            List<CompletableFuture<ResultsPage<T>>> futures = new ArrayList<>();
            for (int page = 2; page <= lastPage; page++) {
                int pageNumber = page;
                futures.add(CompletableFuture.supplyAsync(() -> fetchPage(fetcher, pageNumber), pool));
            }

            // Wait for the pages in page order (not completion order) to keep the results sorted.
            for (CompletableFuture<ResultsPage<T>> future : futures) {
                all.addAll(future.join().getResults());
            }
            return all;
        }
        catch (CompletionException e) {
            // A page failed: hand the original TmdbException back to the caller.
            if (e.getCause() instanceof TmdbException tmdbException) {
                throw tmdbException;
            }
            throw e;
        }
        finally {
            pool.shutdownNow();  // stops any requests still waiting if a page failed
        }
    }

    /** Fetches one page; wraps the checked TmdbException so it can be thrown from inside the lambda. */
    private static <T> ResultsPage<T> fetchPage(PageFetcher<T> fetcher, int page) {
        try {
            return fetcher.fetch(page);
        }
        catch (TmdbException e) {
            throw new CompletionException(e);
        }
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
