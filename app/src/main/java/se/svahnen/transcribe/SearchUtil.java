package se.svahnen.transcribe;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure helpers shared by the history search and the in-session search. */
final class SearchUtil{
    private SearchUtil(){}

    /** Case- and accent-insensitive folding that keeps the string length, so match offsets in the
     * folded text can be used directly as span offsets in the original text. */
    static String fold(String s){
        if(s==null)return "";
        char[] o=new char[s.length()];
        for(int i=0;i<o.length;i++){
            char c=Character.toLowerCase(s.charAt(i));
            if(c>127){
                String n=Normalizer.normalize(String.valueOf(c),Normalizer.Form.NFD);
                if(!n.isEmpty())c=n.charAt(0);
            }
            o[i]=c;
        }
        return new String(o);
    }

    /** Folded whitespace-separated query tokens; a leading "kl"/"klockan" is dropped. */
    static String[] tokens(String q){
        String f=fold(q).trim();
        if(f.isEmpty())return new String[0];
        String[] t=f.split("\\s+");
        if(t.length>1&&(t[0].equals("kl")||t[0].equals("kl.")||t[0].equals("klockan")))t=Arrays.copyOfRange(t,1,t.length);
        return t;
    }

    private static final Pattern KL=Pattern.compile("^(?:kl\\.?|klockan)\\s*(.+)$");
    private static final Pattern HMS=Pattern.compile("^(\\d{1,2})(?:[:.](\\d{2})(?:[:.](\\d{2}))?)?$");
    private static final Pattern DIGITS=Pattern.compile("^(\\d{3,4})$");

    /**
     * Parses a clock-time query ("14:30", "14.30", "1430", "14:30:15", "kl 14", "14").
     * Returns {loSecondOfDay, hiSecondOfDay, explicit} or null. explicit=1 when a separator or "kl"
     * makes it unambiguous that a time is meant; bare digits are only a time as a fallback.
     */
    static int[] parseTime(String raw){
        if(raw==null)return null;
        String s=fold(raw).trim();
        int explicit=0;
        Matcher k=KL.matcher(s);
        if(k.matches()){s=k.group(1).trim();explicit=1;}
        Matcher m=HMS.matcher(s);
        if(m.matches()){
            int h=Integer.parseInt(m.group(1));
            if(h>23)return null;
            if(m.group(2)==null)return new int[]{h*3600,h*3600+3599,explicit};
            int mi=Integer.parseInt(m.group(2));
            if(mi>59)return null;
            if(m.group(3)==null)return new int[]{h*3600+mi*60,h*3600+mi*60+59,1};
            int se=Integer.parseInt(m.group(3));
            if(se>59)return null;
            int t=h*3600+mi*60+se;
            return new int[]{t,t,1};
        }
        Matcher d=DIGITS.matcher(s);
        if(d.matches()){
            int v=Integer.parseInt(d.group(1)),h=v/100,mi=v%100;
            if(h>23||mi>59)return null;
            return new int[]{h*3600+mi*60,h*3600+mi*60+59,explicit};
        }
        return null;
    }

    /** Local-time second of day for an epoch in milliseconds. */
    static int sod(long epochMs){
        long l=epochMs+TimeZone.getDefault().getOffset(epochMs);
        return (int)Math.floorMod(l/1000,86400L);
    }

    /** Circular distance in seconds between [s,e] and [lo,hi] (0 when they overlap). */
    static long rangeDistance(long s,long e,long lo,long hi){
        long best=Long.MAX_VALUE;
        for(int sh=-86400;sh<=86400;sh+=86400){
            long gap=Math.max(0,Math.max(lo-(e+sh),(s+sh)-hi));
            if(gap<best)best=gap;
        }
        return best;
    }

    /** Does a session that starts at second-of-day s0 and lasts durSec cover any of [lo,hi]? */
    static boolean spanCovers(int s0,long durSec,int lo,int hi){
        if(durSec>=86400)return true;
        long s1=s0+durSec;
        for(int sh=0;sh<=86400;sh+=86400)if(lo+sh<=s1&&hi+sh>=s0)return true;
        return false;
    }

    /** {all occurrences, occurrences as a whole word} of an already folded token in folded text. */
    static int[] countHits(String text,String t){
        int all=0,word=0,from=0,n=t.length();
        if(n==0)return new int[]{0,0};
        while((from=text.indexOf(t,from))>=0){
            all++;
            boolean l=from==0||!Character.isLetterOrDigit(text.charAt(from-1));
            int e=from+n;
            boolean r=e>=text.length()||!Character.isLetterOrDigit(text.charAt(e));
            if(l&&r)word++;
            from=e;
        }
        return new int[]{all,word};
    }

    static String pad2(int v){return v<10?"0"+v:String.valueOf(v);}
    static final String[] MONTHS={"januari","februari","mars","april","maj","juni","juli","augusti","september","oktober","november","december"};
    static final String[] WEEKDAYS={"mandag","tisdag","onsdag","torsdag","fredag","lordag","sondag"}; // folded: måndag, lördag, söndag
    static final Locale SV=new Locale("sv","SE");
}
