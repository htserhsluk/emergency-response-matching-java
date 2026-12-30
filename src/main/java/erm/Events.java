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
    static final String DEAD="matching.dlq";
    @Bean Queue deadQueue(){return new Queue(DEAD,true);}

    static void confirmed(RabbitTemplate rabbit,String destination,byte[] bytes) throws Exception {
        var confirmation=new CorrelationData();
        var msg=MessageBuilder.withBody(bytes).setDeliveryMode(MessageDeliveryMode.PERSISTENT)
            .setContentType("application/json").build();
        rabbit.send("",destination,msg,confirmation);
        if(!confirmation.getFuture().get(4,TimeUnit.SECONDS).isAck() || confirmation.getReturned()!=null)
            throw new IllegalStateException("Delivery not confirmed");
    }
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
    void process(@RequestBody Events.Job job){
        try{workflow.process(job.requestId(),job.generation());}
        catch(RuntimeException failure){
            System.getLogger("delivery").log(System.Logger.Level.WARNING,"Match deferred for "+job.requestId(),failure);
            workflow.defer(job);
        }
    }

    private record Pending(Events.Job job,long revision,boolean paused){}
    @Scheduled(fixedDelay=400)
    void publish(){
        for(int i=0;i<3;i++){
            try{
                var jdbc=db.shard(i);
                var batch=jdbc.query("""
                    select request_id,generation,revision,body#>>'{matching,state}'='PAUSED'
                    from outbox join requests on requests.id=outbox.request_id
                    where coalesce((body#>>'{matching,retryAfter}')::timestamptz,now()) <= now()
                    order by queued_at limit 20
                    """,(rs,n)->new Pending(new Events.Job(rs.getString(1),rs.getLong(2)),rs.getLong(3),rs.getBoolean(4)));
                for(var row:batch){
                    var job=row.job();
                    Events.confirmed(rabbit,row.paused()?Events.DEAD:Events.NAME,Util.MAPPER.writeValueAsBytes(job));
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
    private final RabbitTemplate rabbit;
    Worker(Remote remote,RabbitTemplate rabbit){this.remote=remote;this.rabbit=rabbit;}

    static Events.Job parse(byte[] bytes){
        try{
            var job=Util.MAPPER.readValue(bytes,Events.Job.class);
            if(job==null||job.generation()<1) return null;
            Util.shard(job.requestId());
            return job;
        }catch(java.io.IOException|IllegalArgumentException e){return null;}
    }
    @RabbitListener(queues=Events.NAME)
    void match(Message message) throws InterruptedException {
        byte[] bytes=message.getBody();
        Events.Job job=parse(bytes);
        try{
            if(job==null) Events.confirmed(rabbit,Events.DEAD,bytes);
            else remote.post("/internal/process",job);
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw e;}
        catch(Exception e){
            Thread.sleep(1000);
            throw new org.springframework.amqp.ImmediateRequeueAmqpException("Retry pending match",e);
        }
    }
}
