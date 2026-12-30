package erm;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="role",havingValue="storage")
class Storage {
    private final UUID boot=UUID.randomUUID();
    private long sequence;
    private final String name=System.getenv("ERM_NODE_ID");
    private final HikariDataSource ds;
    private final Remote remote;
    Storage(Remote remote){
        this.remote=remote;
        ds=Cluster.pool(System.getenv("ERM_DATABASE_URL"),2);
    }
    @Scheduled(fixedDelay=1500)
    void heartbeat(){
        sequence++;
        Cluster.Report report;
        try{
            report=new JdbcTemplate(ds).queryForObject("""
                SELECT NOT pg_is_in_recovery(), CASE WHEN pg_is_in_recovery()
                THEN pg_last_wal_replay_lsn() ELSE pg_current_wal_flush_lsn() END
                """,(rs,n)->new Cluster.Report(name,boot,sequence,true,rs.getBoolean(1),rs.getString(2)));
        }catch(RuntimeException e){report=new Cluster.Report(name,boot,sequence,false,false,null);}
        try{remote.post("/internal/nodes/"+(sequence==1?"register":"heartbeat"),report);}
        catch(RuntimeException e){System.getLogger("storage").log(System.Logger.Level.WARNING,"Heartbeat unavailable for "+name);}
    }
    @PreDestroy void close(){ds.close();}
}
