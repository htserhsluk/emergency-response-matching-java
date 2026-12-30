package erm;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "ERM_TEST_JDBC", matches = "jdbc:postgresql:.*")
class WorkflowPostgresTest {
    private final String schema = "workflow_" + UUID.randomUUID().toString().replace("-", "");
    private final JdbcTemplate[] shards = new JdbcTemplate[3];
    private final Cluster db = mock(Cluster.class);
    private JdbcTemplate admin;
    private Workflow workflow;
    private final String req = Util.id("request", "1");

    @BeforeEach void prepare() {
        var url = System.getenv("ERM_TEST_JDBC");
        var user = System.getenv("ERM_TEST_USER");
        var pass = System.getenv("ERM_TEST_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, pass));
        for (int i = 0; i < 3; i++) {
            admin.execute("create schema " + schema + i);
            var source = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema + i, user, pass);
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
            shards[i] = new JdbcTemplate(source);
            when(db.shard(i)).thenReturn(shards[i]);
        }
        when(db.forId(anyString())).thenAnswer(call -> shards[Util.shard(call.getArgument(0))]);
        when(db.tx(anyString(), any())).thenAnswer(call -> {
            JdbcTemplate jdbc = db.forId(call.getArgument(0));
            Function<JdbcTemplate, ?> action = call.getArgument(1);
            return new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()))
                    .execute(tx -> action.apply(jdbc));
        });
        workflow = new Workflow(db);
        request(req);
    }

    @AfterEach void cleanup() {
        for (int i = 0; i < 3; i++) admin.execute("drop schema if exists " + schema + i + " cascade");
    }

    private void request(String id) {
        db.forId(id).update("""
                insert into requests(id,body) values (?,?::jsonb)
                """, id, """
                {"id":"%s","type":"WATER","location":{"latitude":0,"longitude":0},
                "generation":1,"status":"PENDING","createdAt":"2026-01-01T00:00:00Z"}
                """.formatted(id));
    }

    private String resource(String key, double longitude) {
        String id = Util.id("resource", key);
        db.forId(id).update("insert into resources(id,body) values (?,?::jsonb)", id, """
                {"id":"%s","type":"WATER","location":{"latitude":0,"longitude":%s},
                "availability":true,"status":"AVAILABLE"}
                """.formatted(id, longitude));
        return id;
    }

    private ObjectNode body(String id) {
        return Util.json(db.forId(id).queryForObject("select body::text from requests where id=?", String.class, id));
    }

    @Test void ignoresStaleGenerationAndReplaysWithoutTakingAnotherResource() {
        resource("near", 0.001);
        String exact = resource("exact", 0);
        workflow.process(req, 2);
        assertThat(body(req).path("status").asText()).isEqualTo("PENDING");
        workflow.process(req, 1);
        workflow.process(req, 1);
        assertThat(body(req).path("assignedResourceId").asText()).isEqualTo(exact);
        assertThat(body(req).at("/assignment/distanceMeters").asDouble(-1)).isZero();
    }

    @Test void onlyReopensExhaustedRequestWhenNewSupplyFallsWithinCap() {
        resource("too-far", 37);
        workflow.process(req, 1);
        assertThat(body(req).path("status").asText()).isEqualTo("UNMATCHED");
        String inside = resource("inside", 35);
        db.forId(req).update("update requests set checked_at=now()-interval '1 hour'");
        workflow.reconcile();
        assertThat(body(req).path("generation").asLong()).isEqualTo(2);
        workflow.process(req, 2);
        assertThat(body(req).path("assignedResourceId").asText()).isEqualTo(inside);
    }

    @Test void twoRequestsCannotOwnTheSameResource() throws Exception {
        String other = Util.id("request", "2");
        request(other);
        String id = resource("single", 0);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> workflow.process(req, 1));
            var second = workers.submit(() -> workflow.process(other, 1));
            first.get();
            second.get();
        }
        String owner = db.forId(id).queryForObject("select body->>'assignedRequestId' from resources where id=?", String.class, id);
        assertThat(owner).isIn(req, other);
        assertThat(body(owner).path("assignedResourceId").asText()).isEqualTo(id);
        assertThat(body(owner.equals(req) ? other : req).path("status").asText()).isEqualTo("UNMATCHED");
    }
    @Test void uncertainReservationReusesOriginalOwnerEvenWhenCloserSupplyArrives(){
        String original=resource("already-taken",1);
        double distance=Util.distance(body(req).get("location"),Util.json("{\"latitude\":0,\"longitude\":1}"));
        var intent=Util.json("{}").put("resourceId",original).put("generation",1).put("distanceMeters",distance);
        db.forId(req).update("update requests set body=?::jsonb,intent=?::jsonb where id=?",
            body(req).put("status","ASSIGNING").toString(),intent.toString(),req);
        db.forId(original).update("""
            update resources set body=body || jsonb_build_object('availability',false,
               'status','ALLOCATED','assignedRequestId',?::text) where id=?
            """,req,original);
        String closer=resource("new",0);
        workflow.process(req,1);
        assertThat(body(req).path("assignedResourceId").asText()).isEqualTo(original);
        assertThat(db.forId(closer).queryForObject("select body->>'status' from resources where id=?",String.class,closer)).isEqualTo("AVAILABLE");
    }

    @Test void unavailableShardPreventsEvenAnExactMatch(){
        resource("exact",0);
        int missing=(Util.shard(req)+1)%3;
        doThrow(new IllegalStateException("offline")).when(db).shard(missing);
        assertThatThrownBy(()->workflow.process(req,1)).hasMessage("offline");
        assertThat(body(req).path("status").asText()).isEqualTo("PENDING");
    }

    @Test void filteredPaginationAndReplay(){
        Commands commands=new Commands(db);
        Views views=new Views(db);
        var item=Util.json("""
            {"type":"SHELTER","location":{"latitude":0,"longitude":0},"availability":false}
            """);
        for(int n=0;n<7;n++){
            String key="resource-fixture-key-"+n;
            var stored=commands.create("resources",key,item);
            assertThat(commands.create("resources",key,item)).isEqualTo(stored);
            assertThatThrownBy(()->commands.create("resources",key,item.deepCopy().put("availability",true)))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        }
        resource("excluded",0);
        String cursor="";
        var ids=new java.util.HashSet<String>();
        do{
            var page=views.resources("UNAVAILABLE","SHELTER","newest",2,cursor);
            for(Object row:(java.util.List<?>)page.get("items")) assertThat(ids.add(((ObjectNode)row).get("id").asText())).isTrue();
            cursor=(String)page.get("next");
        }while(cursor!=null);
        assertThat(ids).hasSize(7);
    }
    @Test void failedReservationKeepsOriginalIntentThroughPauseAndResume(){
        String original=resource("reserved",0);
        var intent=Util.json("{}").put("resourceId",original).put("generation",1).put("distanceMeters",0);
        db.forId(req).update("update requests set body=?::jsonb,intent=?::jsonb where id=?",
            body(req).put("status","ASSIGNING").toString(),intent.toString(),req);
        var event=new Events.Job(req,1);
        workflow.defer(event);
        workflow.defer(event);
        assertThat(body(req).at("/matching/attempts").asInt()).isEqualTo(1);
        assertThat(body(req).at("/matching/state").asText()).isEqualTo("RETRYING");
        for(int n=1;n<8;n++){
            db.forId(req).update("update requests set body=body #- '{matching,retryAfter}' where id=?",req);
            workflow.defer(event);
        }
        workflow.process(req,1);
        assertThat(body(req).at("/matching/state").asText()).isEqualTo("PAUSED");
        var cmd=new Commands(db);
        cmd.match(req,"retry-paused-operation",Util.json("{}"));
        assertThat(body(req).get("generation").asLong()).isEqualTo(1);
        workflow.process(req,1);
        assertThat(body(req).get("assignedResourceId").asText()).isEqualTo(original);
    }
}
