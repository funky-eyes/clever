import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.lang.management.ManagementFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

public class IndependentClient {
 static final JsonMapper JSON=JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
 static boolean invoke(HttpClient client,URI url,String token,String method,int id){try{
  var params=JSON.createObjectNode();var meta=params.putObject("_meta");meta.put("io.modelcontextprotocol/protocolVersion","2026-07-28");meta.putObject("io.modelcontextprotocol/clientCapabilities");if(method.equals("tools/call")){params.put("name","immediate");params.putObject("arguments");}
  var body=JSON.createObjectNode().put("jsonrpc","2.0").put("id",id).put("method",method);body.set("params",params);
  var b=HttpRequest.newBuilder(url).version(HttpClient.Version.HTTP_1_1).timeout(Duration.ofSeconds(10)).header("Authorization","Bearer "+token).header("Content-Type","application/json").header("Accept","application/json, text/event-stream").header("MCP-Protocol-Version","2026-07-28").header("Mcp-Method",method);if(method.equals("tools/call"))b.header("Mcp-Name","immediate");
  var response=client.send(b.POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build(),HttpResponse.BodyHandlers.ofByteArray());
  if(response.statusCode()!=200||response.version()!=HttpClient.Version.HTTP_1_1||response.body().length>1048576||!response.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT).startsWith("application/json"))return false;
  var value=JSON.readTree(response.body());var result=value.path("result");if(!"2.0".equals(value.path("jsonrpc").asText())||value.path("id").asInt()!=id||value.has("error")||!result.isObject())return false;
  if(method.equals("tools/list"))return result.path("tools").isArray();
  boolean found=false;for(var item:result.path("content"))if("text".equals(item.path("type").asText())&&"ok".equals(item.path("text").asText()))found=true;return found&&!result.path("isError").asBoolean(false)&&"complete".equals(result.path("resultType").asText());
 }catch(Exception e){return false;}}
 public static void main(String[] args) throws Exception {
  if(args.length!=6)throw new IllegalArgumentException("url method concurrency requests warmup-per-worker credential-file");
  URI url=URI.create(args[0]);String method=args[1];int workers=Integer.parseInt(args[2]),count=Integer.parseInt(args[3]),warmup=Integer.parseInt(args[4]);
  if(!Set.of("tools/list","tools/call").contains(method)||workers<1||workers>64||count<workers||warmup<0||warmup>500||!"http".equals(url.getScheme())||!Set.of("10.42.1.225","10.42.0.226").contains(url.getHost())||!"/mcp".equals(url.getPath()))throw new IllegalArgumentException("invalid fixture arguments");
  String token=Files.readString(Path.of(args[5])).trim();var client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build();
  long delay=Long.parseLong(System.getenv().getOrDefault("BENCH_DELAY_MS","0"));long[] nanos=new long[count];AtomicInteger next=new AtomicInteger(),errors=new AtomicInteger(),warmErrors=new AtomicInteger();CountDownLatch ready=new CountDownLatch(workers),start=new CountDownLatch(1),done=new CountDownLatch(workers);var pool=Executors.newVirtualThreadPerTaskExecutor();
  for(int k=0;k<workers;k++)pool.submit(()->{try{for(int i=0;i<warmup;i++)if(!invoke(client,url,token,method,i+1))warmErrors.incrementAndGet();ready.countDown();start.await();for(;;){int n=next.getAndIncrement();if(n>=count)break;long t=System.nanoTime();boolean ok=invoke(client,url,token,method,n+1);long d=Math.max(1,System.nanoTime()-t);nanos[n]=ok?d:-d;if(!ok)errors.incrementAndGet();if(delay>0)Thread.sleep(delay);}}catch(InterruptedException e){Thread.currentThread().interrupt();}finally{done.countDown();}});
  ready.await();if(warmErrors.get()!=0){pool.close();client.close();throw new IllegalStateException("warmup failed");}String barrier=System.getenv("BENCH_BARRIER_PREFIX");if(barrier!=null&&!barrier.isBlank()){Path readyFile=Path.of(barrier+".ready"),goFile=Path.of(barrier+".go");Files.writeString(readyFile,"ready");long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);while(!Files.exists(goFile)){if(System.nanoTime()>deadline)throw new IllegalStateException("barrier timeout");Thread.sleep(10);}}var os=(com.sun.management.OperatingSystemMXBean)ManagementFactory.getOperatingSystemMXBean();long cpu0=os.getProcessCpuTime();Instant wall=Instant.now();long t=System.nanoTime();start.countDown();done.await();long elapsed=System.nanoTime()-t;long cpu=os.getProcessCpuTime()-cpu0;pool.close();client.close();
  long[] good=Arrays.stream(nanos).filter(x->x>0).sorted().toArray();double mean=Arrays.stream(good).average().orElse(0)/1e6;var r=JSON.createObjectNode();r.put("client","jdk-httpclient").put("url_host",url.getHost()).put("method",method).put("concurrency",workers).put("delay_ms",delay).put("requests",count).put("warmup_per_worker",warmup).put("successes",good.length).put("errors",errors.get()).put("elapsed_seconds",elapsed/1e9).put("started_utc",wall.toString()).put("ended_utc",wall.plusNanos(elapsed).toString()).put("cpu_cores",(double)cpu/elapsed).put("rps",good.length/(elapsed/1e9)).put("mean_ms",mean);
  if(good.length>0)r.put("p50_ms",good[(int)Math.ceil(good.length*.5)-1]/1e6).put("p95_ms",good[(int)Math.ceil(good.length*.95)-1]/1e6).put("p99_ms",good[(int)Math.ceil(good.length*.99)-1]/1e6);
  System.out.println(JSON.writeValueAsString(r));if(errors.get()>0)System.exit(2);
 }
}
