package erm;

import com.zaxxer.hikari.*;
import jakarta.annotation.PreDestroy;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@ConditionalOnProperty(name="role",havingValue="coordinator")
class Cluster {
    record Route(String nodeId,long version){}
    record Change(String nodeId,long expectedVersion){}
    record Report(String nodeId,UUID boot,long sequence,boolean reachable,boolean primary,String wal){}
    record Seen(Instant received,Report report){
        boolean fresh(){return received.isAfter(Instant.now().minusSeconds(9));}
    }
    private final Map<String,Seen> nodes=new ConcurrentHashMap<>();
    private final Set<UUID> retired=new HashSet<>();
    private final Map<String,JdbcTemplate> pools=new ConcurrentHashMap<>();
    private final Path file=Path.of(System.getenv("ERM_CONTROL_FILE"));
    private volatile Route[] routes;

    Cluster() throws IOException {
        if(Files.exists(file)) routes=Util.MAPPER.readValue(file.toFile(),Route[].class);
        else save(new Route[]{new Route("node-0a",1),new Route("node-1a",1),new Route("node-2a",1)});
        if(routes.length!=3) throw new IOException("Expected three routes");
        for(int i=0;i<3;i++) if(!routes[i].nodeId.matches("node-"+i+"[ab]") || routes[i].version<1)
            throw new IOException("Invalid control file");
    }
    private void save(Route[] next) throws IOException {
        Path tmp=file.resolveSibling("routes.tmp");
        Files.write(tmp,Util.MAPPER.writeValueAsBytes(next),StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING,StandardOpenOption.SYNC);
        Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        routes=next;
    }
    @GetMapping("/internal/routes") Route[] routes(){return routes.clone();}
    @GetMapping("/internal/nodes") Map<String,Seen> nodes(){return Map.copyOf(nodes);}
    @PostMapping({"/internal/nodes/register","/internal/nodes/heartbeat"})
    synchronized void observe(@RequestBody Report r){
        if(r.nodeId==null || !r.nodeId.matches("node-[0-2][ab]")||r.boot==null||r.sequence<1) throw new IllegalArgumentException();
        Seen old=nodes.get(r.nodeId);
        if(retired.contains(r.boot)) throw new ResponseStatusException(CONFLICT);
        if(old!=null){
            if(!r.boot.equals(old.report.boot)) retired.add(old.report.boot);
            else if(r.sequence<=old.report.sequence) throw new ResponseStatusException(CONFLICT);
        }
        nodes.put(r.nodeId,new Seen(Instant.now(),r));
    }
    private boolean primary(String name){
        Seen seen=nodes.get(name);
        return seen!=null && seen.fresh() && seen.report.reachable && seen.report.primary;
    }
    @PutMapping("/internal/routes/{i}")
    synchronized Route promote(@PathVariable int i,@RequestBody Change change) throws IOException{
        if(i<0||i>=3||change.nodeId==null||!change.nodeId.matches("node-"+i+"[ab]")) throw new IllegalArgumentException();
        Route old=routes[i];
        Seen previous=nodes.get(old.nodeId);
        if(old.version!=change.expectedVersion || old.nodeId.equals(change.nodeId) ||
            previous!=null && previous.fresh() || !primary(change.nodeId)) throw new ResponseStatusException(CONFLICT);
        Route[] next=routes.clone();
        next[i]=new Route(change.nodeId,old.version+1);
        initialize(change.nodeId);
        save(next);
        return next[i];
    }
    static HikariDataSource pool(String url,int size){
        HikariConfig cfg=new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername("erm");
        cfg.setPassword(System.getenv("ERM_DB_PASSWORD"));
        cfg.setMaximumPoolSize(size);
        cfg.setMinimumIdle(0); cfg.setInitializationFailTimeout(-1);
        cfg.setConnectionTimeout(2500);
        cfg.addDataSourceProperty("connectTimeout","2");
        cfg.addDataSourceProperty("socketTimeout","5");
        cfg.addDataSourceProperty("options","-c statement_timeout=9500 -c lock_timeout=2000");
        return new HikariDataSource(cfg);
    }
    private JdbcTemplate initialize(String name){
        return pools.computeIfAbsent(name,n->{
            String address=System.getenv().getOrDefault("ERM_JDBC_"+n.substring(5),"jdbc:postgresql://db-"+n.substring(5)+":5432/erm");
            HikariDataSource ds=pool(address,10);
            try{
                JdbcTemplate j=new JdbcTemplate(ds);
                if(Boolean.TRUE.equals(j.queryForObject("select pg_is_in_recovery()",Boolean.class))) throw new IllegalStateException();
                new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
                return j;
            }catch(RuntimeException e){ds.close();throw e;}
        });
    }
    JdbcTemplate shard(int i){
        Route route=routes[i];
        if(!primary(route.nodeId)) throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        return initialize(route.nodeId);
    }
    JdbcTemplate forId(String id){return shard(Util.shard(id));}
    <T> T tx(String id,Function<JdbcTemplate,T> action){
        int i=Util.shard(id);
        Route start=routes[i];
        JdbcTemplate jdbc=shard(i);
        TransactionTemplate tx=new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        tx.setTimeout(6);
        return tx.execute(status->{
            T answer=action.apply(jdbc);
            if(start!=routes[i]||!primary(start.nodeId)) throw new ResponseStatusException(SERVICE_UNAVAILABLE);
            return answer;
        });
    }
    void ready(){
        for(int i=0;i<3;i++) if(Boolean.TRUE.equals(shard(i).queryForObject("select pg_is_in_recovery()",Boolean.class)))
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
    }
    @PreDestroy void close(){pools.values().forEach(j->((HikariDataSource)j.getDataSource()).close());}
}
