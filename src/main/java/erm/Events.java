package erm;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.*;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;

@Configuration
@ConditionalOnExpression("'${role}'=='coordinator' or '${role}'=='matching'")
class Events {
    static final String NAME="matching.work";
    @Bean Queue workQueue(){return new Queue(NAME,true);}
    record Job(String requestId,long generation){}
    static void enqueue(JdbcTemplate j,ObjectNode r){
        j.update("""
            insert into outbox(request_id,generation) values(?,?)
            on conflict(request_id,generation) do update set revision=outbox.revision+1
            """,r.get("id").asText(),r.get("generation").asLong());
    }
    static void notifyAssignment(JdbcTemplate j,ObjectNode request){
        String req=request.get("id").asText();
        String resource=request.get("assignedResourceId").asText();
        String id=Util.id("assignment",req+":"+request.get("generation")+":"+resource);
        ObjectNode notice=Util.json("{}").put("id",id).put("requestId",req).put("assignmentId",id)
            .put("resourceId",resource).put("recipient","demo").put("createdAt",Instant.now().toString());
        j.update("insert into notifications(id,body) values(?,?::jsonb)",id,notice.toString());
    }
}

@RestController
@ConditionalOnProperty(name="role",havingValue="coordinator")
class Delivery {
    private final Cluster db;
    private final RabbitTemplate rabbit;
    private final Workflow workflow;
    Delivery(Cluster db,RabbitTemplate rabbit,Workflow workflow){
        this.db=db;this.rabbit=rabbit;this.workflow=workflow;
    }
    @PostMapping("/internal/process")
    void process(@RequestBody Events.Job job){workflow.process(job.requestId(),job.generation());}

    private record Pending(Events.Job job,long revision){}
    @Scheduled(fixedDelay=400)
    void publish(){
        for(int i=0;i<3;i++){
            try{
                var jdbc=db.shard(i);
                var batch=jdbc.query("select request_id,generation,revision from outbox order by queued_at limit 20",
                    (rs,n)->new Pending(new Events.Job(rs.getString(1),rs.getLong(2)),rs.getLong(3)));
                for(var row:batch){
                    var job=row.job();
                    var confirmation=new CorrelationData();
                    var msg=MessageBuilder.withBody(Util.MAPPER.writeValueAsBytes(job))
                        .setDeliveryMode(MessageDeliveryMode.PERSISTENT).setContentType("application/json").build();
                    rabbit.send("",Events.NAME,msg,confirmation);
                    if(confirmation.getFuture().get(4,TimeUnit.SECONDS).isAck() && confirmation.getReturned()==null)
                        jdbc.update("delete from outbox where request_id=? and generation=? and revision=?",
                            job.requestId(),job.generation(),row.revision());
                }
            }catch(InterruptedException e){Thread.currentThread().interrupt();return;}
            catch(Exception e){
                System.getLogger("delivery").log(System.Logger.Level.DEBUG,"Outbox deferred on shard "+i,e);
            }
        }
    }
}

@Component
@ConditionalOnProperty(name="role",havingValue="matching")
class Worker {
    private final Remote remote;
    Worker(Remote remote){this.remote=remote;}
    @RabbitListener(queues=Events.NAME)
    void match(byte[] bytes) throws java.io.IOException,InterruptedException {
        Events.Job job=Util.MAPPER.readValue(bytes,Events.Job.class);
        try{remote.post("/internal/process",job);}
        catch(RuntimeException e){
            Thread.sleep(1000);
            throw new org.springframework.amqp.ImmediateRequeueAmqpException("Retry pending match",e);
        }
    }
}
