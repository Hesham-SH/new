package adaptivelimiter.api;

import adaptivelimiter.bench.ResultsTable;
import adaptivelimiter.bench.RunResult;
import adaptivelimiter.bench.Scenario;
import adaptivelimiter.bench.ScenarioRunner;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Drives benchmark runs over HTTP.
 *
 * <p>Deliberately returns markdown as {@code text/plain} rather than JSON: the output of this
 * endpoint is meant to be pasted straight into the README, and a JSON blob would need a formatting
 * step in between where numbers could be massaged.
 *
 * <p>These calls block for the full duration of the scenario — tens of seconds per strategy, a few
 * minutes for the full sweep. That is fine for a benchmark tool invoked by a human, but it is the
 * kind of endpoint that has no business existing in a service that takes real traffic.
 */
@Path("/bench")
public class BenchResource {

    private final ScenarioRunner runner;

    @Inject
    public BenchResource(ScenarioRunner runner) {
        this.runner = runner;
    }

    @GET
    @Path("/scenarios")
    @Produces(MediaType.TEXT_PLAIN)
    public String scenarios() {
        return Scenario.all().stream()
                .map(Scenario::name)
                .collect(Collectors.joining("\n"));
    }

    @POST
    @Path("/run/{scenario}")
    @Produces(MediaType.TEXT_PLAIN)
    public String run(@PathParam("scenario") String name) throws InterruptedException {
        Scenario scenario = lookup(name);
        return ResultsTable.render(scenario, runner.run(scenario));
    }

    @POST
    @Path("/run")
    @Produces(MediaType.TEXT_PLAIN)
    public String runAll() throws InterruptedException {
        StringBuilder out = new StringBuilder();
        for (Scenario scenario : Scenario.all()) {
            out.append(ResultsTable.render(scenario, runner.run(scenario))).append("\n");
        }
        return out.toString();
    }

    @POST
    @Path("/run/{scenario}/series")
    @Produces(MediaType.TEXT_PLAIN)
    public String series(@PathParam("scenario") String name) throws InterruptedException {
        List<RunResult> results = runner.run(lookup(name));
        return ResultsTable.renderLimitSeries(results);
    }

    /**
     * Resolves a scenario name, or reports 404.
     *
     * <p>Letting the underlying {@link IllegalArgumentException} escape would surface a mistyped
     * path parameter as a 500, which tells the caller the server is broken when in fact their
     * request was.
     */
    private static Scenario lookup(String name) {
        try {
            return Scenario.byName(name);
        } catch (IllegalArgumentException e) {
            throw new NotFoundException(
                    "unknown scenario '" + name + "'; try GET /bench/scenarios", e);
        }
    }
}
