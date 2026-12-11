import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

public class Replay {
    static final int DEPTH = 10;
    record Event(boolean bid, int price, int delta, int boundaryPrice, int boundaryQty) {}
    record Quote(int ask, int askQty, int bid, int bidQty) {}
    record Data(int[] seed, Event[] events) {}
    static class Side {
        final NavigableMap<Integer,Integer> levels;
        final boolean cached;
        int best, bestQty;
        Side(boolean bid, boolean cached) {
            levels = new TreeMap<>(bid ? Comparator.<Integer>reverseOrder() : Comparator.<Integer>naturalOrder());
            this.cached = cached;
        }
        void put(int price, int qty) {
            if (qty == 0) levels.remove(price); else levels.put(price,qty);
            if (!cached) return;
            if (price == best && qty == 0) {
                var first = levels.firstEntry();
                best = first == null ? 0 : first.getKey();
                bestQty = first == null ? 0 : first.getValue();
            } else if (qty > 0 && (bestQty == 0 || levels.comparator().compare(price,best) <= 0)) {
                best = price;
                bestQty = qty;
            }
        }
        void apply(Event e) {
            if (e.delta == 0) return;
            int qty = levels.getOrDefault(e.price,0) + e.delta;
            if (qty < 0) throw new IllegalStateException("negative visible quantity at " + e.price);
            put(e.price,qty);
            if (levels.size() > DEPTH) levels.pollLastEntry();
            if (e.boundaryQty > 0) {
                if (levels.size() != DEPTH-1 || levels.containsKey(e.boundaryPrice) ||
                    levels.comparator().compare(e.boundaryPrice,levels.lastKey()) <= 0)
                    throw new IllegalStateException("invalid newly visible boundary");
                put(e.boundaryPrice,e.boundaryQty);
            }
        }
    }
    interface Engine {
        Quote step(Event e);
        boolean matches(int[] row,int count);
    }
    static class ArraySide {
        final int[] prices=new int[DEPTH], sizes=new int[DEPTH];
        final boolean bid;
        ArraySide(boolean bid) {this.bid=bid;}
        void apply(Event e) {
            if(e.delta==0) return;
            int i=0;
            while(i<DEPTH && (bid ? prices[i]>e.price : prices[i]<e.price)) i++;
            if(i==DEPTH) {
                if(e.delta<0) throw new IllegalStateException("unknown removal");
                return;
            }
            if(prices[i]==e.price) {
                sizes[i]+=e.delta;
                if(sizes[i]>0) return;
                if(sizes[i]<0 || e.boundaryQty<=0) throw new IllegalStateException("invalid removal");
                shift(i+1,i,DEPTH-i-1);
                prices[DEPTH-1]=e.boundaryPrice;
                sizes[DEPTH-1]=e.boundaryQty;
            } else {
                if(e.delta<=0) throw new IllegalStateException("unknown price");
                shift(i,i+1,DEPTH-i-1);
                prices[i]=e.price;
                sizes[i]=e.delta;
            }
        }
        void shift(int src,int dst,int n) {
            System.arraycopy(prices,src,prices,dst,n);
            System.arraycopy(sizes,src,sizes,dst,n);
        }
    }
    static class ArrayBook implements Engine {
        final ArraySide ask=new ArraySide(false),bid=new ArraySide(true);
        ArrayBook(int[] seed) {
            for(int i=0;i<DEPTH;i++) {
                ask.prices[i]=seed[4*i]; ask.sizes[i]=seed[4*i+1];
                bid.prices[i]=seed[4*i+2]; bid.sizes[i]=seed[4*i+3];
            }
        }
        public Quote step(Event e) {
            (e.bid ? bid : ask).apply(e);
            return new Quote(ask.prices[0],ask.sizes[0],bid.prices[0],bid.sizes[0]);
        }
        public boolean matches(int[] row,int count) {
            for(int i=0;i<count;i++) {
                if(ask.prices[i]!=row[4*i] || ask.sizes[i]!=row[4*i+1] ||
                   bid.prices[i]!=row[4*i+2] || bid.sizes[i]!=row[4*i+3]) return false;
            }
            return true;
        }
    }
    static long pack(int price, int qty) {
        return ((long)price << 32) | Integer.toUnsignedLong(qty);
    }
    static int price(long level) { return (int)(level >>> 32); }
    static class PackedBook implements Engine {
        final long[] ask=new long[DEPTH], bid=new long[DEPTH];
        PackedBook(int[] seed) {
            for(int i=0;i<DEPTH;i++) {
                ask[i]=pack(seed[4*i],seed[4*i+1]);
                bid[i]=pack(seed[4*i+2],seed[4*i+3]);
            }
        }
        void apply(Event e) {
            if(e.delta==0) return;
            long[] side=e.bid ? bid : ask;
            int i=0;
            while(i<DEPTH && (e.bid ? price(side[i])>e.price : price(side[i])<e.price)) i++;
            if(i==DEPTH) {
                if(e.delta<0) throw new IllegalStateException("unknown removal");
                return;
            }
            if(price(side[i])==e.price) {
                int qty=(int)side[i]+e.delta;
                if(qty>0) { side[i]=pack(e.price,qty); return; }
                if(qty<0 || e.boundaryQty<=0) throw new IllegalStateException("invalid removal");
                System.arraycopy(side,i+1,side,i,DEPTH-i-1);
                side[DEPTH-1]=pack(e.boundaryPrice,e.boundaryQty);
            } else {
                if(e.delta<=0) throw new IllegalStateException("unknown price");
                System.arraycopy(side,i,side,i+1,DEPTH-i-1);
                side[i]=pack(e.price,e.delta);
            }
        }
        public Quote step(Event e) {
            apply(e);
            return new Quote(price(ask[0]),(int)ask[0],price(bid[0]),(int)bid[0]);
        }
        public boolean matches(int[] row,int count) {
            for(int i=0;i<count;i++)
                if(ask[i]!=pack(row[4*i],row[4*i+1]) || bid[i]!=pack(row[4*i+2],row[4*i+3])) return false;
            return true;
        }
    }
    enum Comparison {
        cache, arrays, packed;
        Engine create(int[] seed, boolean alternative) {
            return switch(this) {
                case cache -> new Book(seed,alternative);
                case arrays -> alternative ? new ArrayBook(seed) : new Book(seed,false);
                case packed -> alternative ? new PackedBook(seed) : new ArrayBook(seed);
            };
        }
    }
    static class Book implements Engine {
        final Side ask,bid;
        Book(int[] seed, boolean cached) {
            ask=new Side(false,cached); bid=new Side(true,cached);
            for (int k=0;k<seed.length;k+=4) {
                ask.put(seed[k],seed[k+1]); bid.put(seed[k+2],seed[k+3]);
            }
        }
        public Quote step(Event e) {
            (e.bid ? bid : ask).apply(e);
            if (ask.cached) return new Quote(ask.best,ask.bestQty,bid.best,bid.bestQty);
            var a=ask.levels.firstEntry(); var b=bid.levels.firstEntry();
            return new Quote(a.getKey(),a.getValue(),b.getKey(),b.getValue());
        }
        public boolean matches(int[] row,int count) {
            var a=ask.levels.entrySet().iterator(); var b=bid.levels.entrySet().iterator();
            for(int k=0;k<count*4;k+=4) {
                if(!a.hasNext() || !b.hasNext()) return false;
                var x=a.next(); var y=b.next();
                if(x.getKey()!=row[k] || x.getValue()!=row[k+1] ||
                   y.getKey()!=row[k+2] || y.getValue()!=row[k+3]) return false;
            }
            return true;
        }
    }
    static int[] parseRow(String line) {
        int[] row=Arrays.stream(line.split(",")).mapToInt(Integer::parseInt).toArray();
        if(row.length!=40) throw new IllegalArgumentException("expected ten levels per side");
        return row;
    }
    static BufferedReader reader(ZipFile zip,String suffix) throws IOException {
        var entry=zip.stream().filter(e->e.getName().endsWith(suffix)).findFirst().orElseThrow();
        return new BufferedReader(new InputStreamReader(zip.getInputStream(entry),StandardCharsets.US_ASCII));
    }
    static Data validate(Path path, Comparison comparison) throws IOException {
        try(var zip=new ZipFile(path.toFile());var msgs=reader(zip,"message_10.csv");var refs=reader(zip,"orderbook_10.csv")) {
            msgs.readLine(); int[] prev=parseRow(refs.readLine()),seed=prev.clone();
            Engine base=comparison.create(seed,false), fast=comparison.create(seed,true);
            var events=new ArrayList<Event>(); int hints=0,pair=0,baseTop=0,fastTop=0,baseDepth=0,fastDepth=0;
            String line;
            while((line=msgs.readLine())!=null) {
                int[] row=parseRow(Objects.requireNonNull(refs.readLine()));
                String[] m=line.split(",");
                int type=Integer.parseInt(m[1]),qty=Integer.parseInt(m[3]),price=Integer.parseInt(m[4]),dir=Integer.parseInt(m[5]);
                if(dir!=1 && dir!=-1) throw new IllegalArgumentException("direction");
                boolean bid=dir==1; int offset=bid?2:0;
                int delta=switch(type){case 1 -> qty; case 2,3,4 -> -qty; case 5 -> 0; default -> throw new IllegalArgumentException("type "+type);};
                // Only a complete removal of a previously visible price can reveal level eleven.
                boolean reveal=false;
                if(delta<0) for(int k=offset;k<40;k+=4)
                    if(prev[k]==price && prev[k+1]==qty) {reveal=true;break;}
                int last=36+offset;
                Event e=new Event(bid,price,delta,reveal?row[last]:0,reveal?row[last+1]:0);
                if(reveal) hints++;
                var a=base.step(e); var b=fast.step(e);
                var truth=new Quote(row[0],row[1],row[2],row[3]);
                if(!a.equals(b)) pair++;
                if(!a.equals(truth)) baseTop++;
                if(!b.equals(truth)) fastTop++;
                if(!base.matches(row,10)) baseDepth++;
                if(!fast.matches(row,10)) fastDepth++;
                events.add(e); prev=row;
            }
            if(refs.readLine()!=null) throw new IOException("unpaired reference rows");
            System.out.printf("events=%d boundary_reveals=%d pair_quote_diff=%d baseline_quote_diff=%d alternative_quote_diff=%d baseline_depth_diff=%d alternative_depth_diff=%d%n",events.size(),hints,pair,baseTop,fastTop,baseDepth,fastDepth);
            if(pair+baseTop+fastTop+baseDepth+fastDepth!=0) throw new IllegalStateException("validation failed");
            return new Data(seed,events.toArray(Event[]::new));
        }
    }
    static volatile long sink;
    record Result(double rate,long p99) {}
    static Result run(Data data,boolean cached,boolean timed,Comparison comparison) {
        Engine book=comparison.create(data.seed,cached);
        long[] samples=timed?new long[data.events.length]:null;
        long hash=0,start=System.nanoTime();
        for(int i=0;i<data.events.length;i++) {
            long t=timed?System.nanoTime():0;
            Quote q=book.step(data.events[i]);
            if(timed) samples[i]=System.nanoTime()-t;
            hash+=q.ask+31L*q.bid+q.askQty+q.bidQty;
        }
        long elapsed=System.nanoTime()-start;
        sink=hash;
        if(timed) Arrays.sort(samples);
        return new Result(data.events.length*1e9/elapsed,timed?samples[(int)Math.ceil(samples.length*.99)-1]:0);
    }
    public static void main(String[] args) throws IOException {
        Comparison comparison=args.length>1 ? Comparison.valueOf(args[1]) : Comparison.cache;
        int offset=args.length>2 ? Integer.parseInt(args[2])%2 : 0;
        System.out.println("comparison="+comparison+" order_offset="+offset);
        Data data=validate(Path.of(args[0]),comparison);
        for(int i=0;i<4;i++) for(boolean cached:new boolean[]{false,true}) {
            run(data,cached,false,comparison); run(data,cached,true,comparison);
        }
        double[][] rates=new double[2][9];long[][] tails=new long[2][9];
        for(int i=0;i<9;i++) for(int j=0;j<2;j++) {
            int v=(i+j+offset)%2;
            rates[v][i]=run(data,v==1,false,comparison).rate;
            tails[v][i]=run(data,v==1,true,comparison).p99;
            System.out.printf(Locale.ROOT,"trial=%d alternative=%b events_s=%.0f p99_ns=%d%n",i+1,v==1,rates[v][i],tails[v][i]);
        }
        for(int v=0;v<2;v++){
            Arrays.sort(rates[v]);Arrays.sort(tails[v]);
            System.out.printf(Locale.ROOT,"median alternative=%b events_s=%.0f p99_ns=%d%n",v==1,rates[v][4],tails[v][4]);
        }
    }
}


