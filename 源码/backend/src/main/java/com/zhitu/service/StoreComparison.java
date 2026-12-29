package com.zhitu.service;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.ReplaceOptions;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Same key range, same payload bytes, one acknowledged operation per sample. */
@Service
public class StoreComparison {
    private final JdbcTemplate sql;
    private final MongoTemplate mongo;
    private final RedisCacheService cache;
    private final StorageBenchService history;
    private final AtomicBoolean running=new AtomicBoolean();
    private static final String TABLE="bench_compare_v2";
    private static final String PREFIX="zhitu:bench:redis:pair:";
    private static final DateTimeFormatter TS=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    public StoreComparison(JdbcTemplate sql,MongoTemplate mongo,RedisCacheService cache,StorageBenchService history){
        this.sql=sql;this.mongo=mongo;this.cache=cache;this.history=history;
    }
    static int slot(int i,boolean hot){ return hot && i%10<8 ? 0 : (i*73)%256; }
    public List<Map<String,Object>> compare(String mode,int operations, int bytes) throws Exception {
        if(!Arrays.asList("READ","WRITE","HOT_READ","HOT_WRITE","BATCH").contains(mode) || operations<300 || operations>5000 || bytes<64 || bytes>4096)
            throw new IllegalArgumentException("读写对照需 300~5000 次，载荷 64~4096 字节");
        if(!running.compareAndSet(false,true))throw new IllegalStateException("已有三库对照正在运行");
        try {
            if(!cache.ping()) throw new IllegalStateException("Redis 不可用，取消三库比较");
            history.ensureTables();
            sql.execute("CREATE TABLE IF NOT EXISTS bench_compare_v2 (run_id CHAR(36) NOT NULL, slot_id INT NOT NULL, payload VARBINARY(4096) NOT NULL, PRIMARY KEY(run_id,slot_id))");
            List<Map<String,Object>> list=new ArrayList<>();
            boolean batch=mode.equals("BATCH");
            for(int c:batch?new int[]{1}:new int[]{10,50,100}){
                for(String db:Arrays.asList("TiDB","MongoDB","Redis")) list.add(measure(db,mode,c,operations,bytes));
            }
            return list;
        } finally { running.set(false); }
    }
    private Map<String,Object> measure(String db,String mode,int c,int n,int bytes) throws Exception {
        String run=UUID.randomUUID().toString();
        char[] chars=new char[bytes];Arrays.fill(chars,'a');String payload=new String(chars);
        StringRedisTemplate redis=cache.redis();MongoCollection<Document> col=mongo.getCollection(TABLE);
        boolean hot=mode.startsWith("HOT"),write=mode.endsWith("WRITE"),batch=mode.equals("BATCH");
        int count=batch?n:256;
        List<String> keys=new ArrayList<>();
        List<Document> docs=new ArrayList<>();List<Object[]> args=new ArrayList<>();Map<String,String> pairs=new LinkedHashMap<>();
        for(int i=0;i<count;i++){
            String key=PREFIX+run+":"+i;keys.add(key);pairs.put(key,payload);
            docs.add(new Document("_id",key).append("run",run).append("payload",payload));args.add(new Object[]{run,i,payload});
        }
        ExecutorService pool=Executors.newFixedThreadPool(c);
        try {
            List<Double> times=Collections.synchronizedList(new ArrayList<>());
            String begin=TS.format(LocalDateTime.now());long start=System.nanoTime();
            for(int i=0;i<count;i+=100){
                int end=Math.min(count,i+100);long t=System.nanoTime();
                if(db.equals("TiDB"))sql.batchUpdate("INSERT INTO bench_compare_v2(run_id,slot_id,payload) VALUES (?,?,?)",args.subList(i,end));
                else if(db.equals("MongoDB"))col.insertMany(docs.subList(i,end));
                else {
                    Map<String,String> part=new LinkedHashMap<>();for(int k=i;k<end;k++)part.put(keys.get(k),payload);
                    redis.opsForValue().multiSet(part);
                }
                if(batch)times.add((System.nanoTime()-t)/1e6);
            }
            long elapsed=System.nanoTime()-start;
            AtomicInteger seq=new AtomicInteger();List<Future<?>> pending=new ArrayList<>();
            ConcurrentLinkedQueue<String> failures=new ConcurrentLinkedQueue<>();
            if(!batch){
                CountDownLatch gate=new CountDownLatch(1),ready=new CountDownLatch(c);
                for(int i=0;i<c;i++)pending.add(pool.submit(()->{
                    ready.countDown();gate.await();int k;
                    while((k=seq.getAndIncrement())<n){
                        int pos=slot(k,hot); String key=keys.get(pos);
                        String value=write ? (char)('A'+k%26)+payload.substring(1) : payload;
                        long t=System.nanoTime();
                        try {
                            boolean ok;
                            if(db.equals("TiDB")){
                                if(write){sql.update("UPDATE bench_compare_v2 SET payload=? WHERE run_id=? AND slot_id=?",value,run,pos);ok=true;}
                                else ok=payload.equals(sql.queryForObject("SELECT CAST(payload AS CHAR) FROM bench_compare_v2 WHERE run_id=? AND slot_id=?",String.class,run,pos));
                            }else if(db.equals("MongoDB")){
                                if(write)ok=col.updateOne(new Document("_id",key),new Document("$set",new Document("payload",value))).getMatchedCount()==1;
                                else {Document d=col.find(new Document("_id",key)).first();ok=d!=null && payload.equals(d.getString("payload"));}
                            }else{
                                if(write){ redis.opsForValue().set(key,value);ok=true; }else ok=payload.equals(redis.opsForValue().get(key));
                            }
                            double ms=(System.nanoTime()-t)/1e6;
                            if(ok)times.add(ms);else failures.add("value mismatch");
                        }catch(Exception ex){ failures.add(ex.getClass().getSimpleName()); }
                    }
                    return null;
                }));
                if(!ready.await(10,TimeUnit.SECONDS))throw new IllegalStateException("工作线程未就绪");
                begin=TS.format(LocalDateTime.now());start=System.nanoTime();gate.countDown();
                for(Future<?> task:pending)task.get(90,TimeUnit.SECONDS);
                elapsed=System.nanoTime()-start;
            }
            String end=TS.format(LocalDateTime.now());
            long actual=db.equals("TiDB")?sql.queryForObject("SELECT COUNT(*) FROM bench_compare_v2 WHERE run_id=?",Long.class,run):
                db.equals("MongoDB")?col.countDocuments(new Document("run",run)):redis.countExistingKeys(keys);
            if(actual!=count) throw new IllegalStateException("压测隔离区数量不一致："+db);
            int success=batch?n:times.size();
            Map<String,Object> stats=history.buildStats(times,success,n-success,elapsed/1e9,c,batch?"ROWS_PER_SEC":"OPS_PER_SEC");
            stats.put("elapsedMs",elapsed/1e6);stats.put("latencyUnit",batch?"ms/batch":"ms/op");
            Map<String,Object> params=new LinkedHashMap<>();params.put("engine",db);params.put("mode",mode);params.put("bytes",bytes);params.put("totalOps",n);params.put("concurrency",c);params.put("batchSize",batch?100:1);
            Map<String,Object> row=new LinkedHashMap<>();row.put("type","PAIR_"+mode);row.put("label",db+" · "+mode+" · "+c+" 并发");row.put("engine",db);row.put("stats",stats);row.put("params",params);row.put("startTime",begin);row.put("endTime",end);
            String raw=begin+" "+params+"\n"+end+" "+stats+" firstError="+failures.peek()+"\nlatencyMs(sorted)="+times;
            history.persistRecord(row,params,begin,end,raw);return row;
        } finally {
            pool.shutdownNow();pool.awaitTermination(5,TimeUnit.SECONDS);
            if(db.equals("TiDB"))sql.update("DELETE FROM bench_compare_v2 WHERE run_id=?",run);
            else if(db.equals("MongoDB"))col.deleteMany(new Document("run",run));
            else redis.unlink(keys);
        }
    }
}
