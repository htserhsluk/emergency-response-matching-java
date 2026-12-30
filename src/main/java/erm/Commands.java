package erm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@ConditionalOnProperty(name="role",havingValue="coordinator")
class Commands {
    private final Cluster db;
    Commands(Cluster db){this.db=db;}

    static void validate(ObjectNode body,boolean request){
        JsonNode loc=body.path("location"), lat=loc.path("latitude"), lon=loc.path("longitude");
        String details=body.path("details").asText("");
        if(body.size()!=3 || !Set.of("WATER","FOOD","SHELTER","TRANSPORTATION","MEDICINE").contains(body.path("type").asText())
            || loc.size()!=2 || !lat.isNumber() || !lon.isNumber()
            || !(Math.abs(lat.asDouble())<=90) || !(Math.abs(lon.asDouble())<=180)
            || (request ? !body.path("details").isTextual() || details.isBlank() || details.indexOf(0)>=0 ||
                 details.codePointCount(0,details.length())>2000 : !body.path("availability").isBoolean()))
            throw new IllegalArgumentException("Invalid type, coordinates or fields");
    }
    private ObjectNode once(String id,String operation,String key,ObjectNode payload,Function<JdbcTemplate,ObjectNode> action){
        Util.key(key);
        String scope=operation+":"+id+":"+key;
        return db.tx(id,j->{
            j.query("select pg_advisory_xact_lock(hashtextextended(?,0))",rs->{},scope);
            var saved=j.query("select payload::jsonb = ?::jsonb,response from operations where scope=?",
                (rs,n)->{
                    if(!rs.getBoolean(1)) throw new ResponseStatusException(CONFLICT,"Key already used with a different payload");
                    return Util.json(rs.getString(2));
                },payload.toString(),scope);
            if(!saved.isEmpty()) return saved.getFirst();
            ObjectNode result=action.apply(j);
            j.update("insert into operations(scope,payload,response) values(?,?,?::jsonb)",scope,payload.toString(),result.toString());
            return result;
        });
    }
    @PostMapping("/{table:requests|resources}")
    @ResponseStatus(CREATED)
    ObjectNode create(@PathVariable String table,@RequestHeader("Idempotency-Key") String key,@RequestBody ObjectNode body){
        boolean request=table.equals("requests");
        validate(body,request);
        String op=request?"create-request":"register-resource";
        String id=Util.id(op,key);
        return once(id,op,key,body,j->{
            ObjectNode result=body.deepCopy().put("id",id);
            String now=Instant.now().truncatedTo(ChronoUnit.MICROS).toString();
            if(request) result.put("status","PENDING").put("createdAt",now).put("generation",1);
            else result.put("status",body.get("availability").asBoolean()?"AVAILABLE":"UNAVAILABLE").put("registeredAt",now);
            j.update("insert into "+table+"(id,body) values(?,?::jsonb)",id,result.toString());
            if(request) Events.enqueue(j,result);
            return result;
        });
    }
    private ObjectNode load(JdbcTemplate j,String table,String id,boolean lock){
        return j.query("select body from "+table+" where id=?"+(lock?" for update":""),
            (rs,n)->Util.json(rs.getString(1)),id).stream().findFirst().orElseThrow(()->new ResponseStatusException(NOT_FOUND));
    }
    @GetMapping("/{table:requests|resources}/{id}")
    ObjectNode get(@PathVariable String table,@PathVariable String id){
        return load(db.forId(id),table,id,false);
    }
    @PutMapping("/{table:requests|resources}/{id}/status")
    ObjectNode status(@PathVariable String table,@PathVariable String id,@RequestHeader("Idempotency-Key") String key,@RequestBody ObjectNode body){
        String next=body.path("status").asText();
        boolean request=table.equals("requests");
        if(body.size()!=1 || !(request?Set.of("PENDING","ASSIGNING","ASSIGNED","UNMATCHED","COMPLETED"):
            Set.of("AVAILABLE","UNAVAILABLE","ALLOCATED")).contains(next)) throw new IllegalArgumentException();
        return once(id,table+"-status",key,body,j->{
            ObjectNode obj=load(j,table,id,true);
            String old=obj.path("status").asText();
            if(old.equals(next)) return obj;
            if(request ? !(old.equals("ASSIGNED")&&next.equals("COMPLETED")) :
                old.equals("ALLOCATED")||next.equals("ALLOCATED")) throw new ResponseStatusException(CONFLICT,"Forbidden status change");
            obj.put("status",next);
            if(!request) obj.put("availability",next.equals("AVAILABLE"));
            j.update("update "+table+" set body=?::jsonb where id=?",obj.toString(),id);
            return obj;
        });
    }
    @PostMapping("/match/{id}")
    ObjectNode match(@PathVariable String id,@RequestHeader("Idempotency-Key") String key,@RequestBody ObjectNode body){
        if(!body.isEmpty()) throw new IllegalArgumentException();
        return once(id,"match",key,body,j->{
            var obj=load(j,"requests",id,true);
            if("PAUSED".equals(obj.at("/matching/state").asText())){
                int radius=obj.at("/matching/radiusMeters").asInt();
                obj.putObject("matching").put("state","SEARCHING").put("radiusMeters",radius);
                j.update("update requests set body=?::jsonb,checked_at=now() where id=?",obj.toString(),id);
                Events.enqueue(j,obj);
            }
            if("UNMATCHED".equals(obj.path("status").asText())){
                obj.put("status","PENDING").put("generation",obj.get("generation").asLong()+1);
                obj.remove("matching");
                if(j.update("update requests set body=?::jsonb,checked_at=now() where id=? and intent is null",obj.toString(),id)!=1)
                    throw new ResponseStatusException(CONFLICT);
                Events.enqueue(j,obj);
            }
            return obj;
        });
    }
    @GetMapping("/internal/data/{kind:request|resource}:{id}")
    ObjectNode internal(@PathVariable String kind,@PathVariable String id){return get(kind+"s",id);}
    @PutMapping("/internal/data/{kind:request|resource}:{id}")
    ObjectNode write(@PathVariable String kind,@PathVariable String id,@RequestHeader("Idempotency-Key") String key,@RequestBody ObjectNode body){
        String op=body.path("operation").asText();
        if(op.equals("status")) return status(kind+"s",id,key,Util.json("{}").put("status",body.path("status").asText()));
        if(!op.equals(kind.equals("request")?"create-request":"register-resource")||!Util.id(op,key).equals(id)
            || !(body.get(kind) instanceof ObjectNode value)) throw new IllegalArgumentException();
        return create(kind+"s",key,value);
    }
    @DeleteMapping("/internal/data/{kind:request|resource}:{id}")
    void delete(@PathVariable String kind,@PathVariable String id){
        internal(kind,id);
        // All API-created entities have permanent operation history.
        throw new ResponseStatusException(CONFLICT,"Protected operation history");
    }
}
