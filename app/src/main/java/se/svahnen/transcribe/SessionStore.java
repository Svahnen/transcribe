package se.svahnen.transcribe;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Single storage location for sessions: shared Documents/Transcribe, accessed only through
 * MediaStore/ContentResolver (the app owns every file it created, so no storage permission).
 * "Files" handed to the UI are virtual java.io.File objects used purely as identities
 * (name + stable cache key); all I/O goes through this class.
 */
final class SessionStore{
    private static final String TAG="TranscribeStore";
    static final String REL=Environment.DIRECTORY_DOCUMENTS+"/Transcribe/";
    private static final Object LOCK=new Object();

    static final class Entry{
        final String name; final Uri uri; final long size, modified;
        Entry(String n,Uri u,long s,long m){name=n;uri=u;size=s;modified=m;}
    }

    private SessionStore(){}

    static Uri filesUri(){return MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);}

    /** Virtual identity file (never touched on disk). */
    static File virtual(String name){
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),"Transcribe/"+name);
    }

    private static final String[] COLS={MediaStore.Files.FileColumns._ID,MediaStore.Files.FileColumns.DISPLAY_NAME,
        MediaStore.Files.FileColumns.SIZE,MediaStore.Files.FileColumns.DATE_MODIFIED};

    private static Entry fromCursor(Cursor c){
        return new Entry(c.getString(1),ContentUris.withAppendedId(filesUri(),c.getLong(0)),c.getLong(2),c.getLong(3)*1000L);
    }

    /** All session files (json/srt) in Documents/Transcribe that this app can see. */
    static List<Entry> list(Context ctx){
        ArrayList<Entry> out=new ArrayList<>();
        try(Cursor c=ctx.getContentResolver().query(filesUri(),COLS,
            MediaStore.Files.FileColumns.RELATIVE_PATH+"=? AND (" +MediaStore.Files.FileColumns.DISPLAY_NAME+" LIKE '%.json' OR "+MediaStore.Files.FileColumns.DISPLAY_NAME+" LIKE '%.srt')",
            new String[]{REL},null)){
            if(c!=null)while(c.moveToNext())out.add(fromCursor(c));
        }catch(Exception e){Log.w(TAG,"list failed",e);}
        return out;
    }

    static Entry find(Context ctx,String name){
        try(Cursor c=ctx.getContentResolver().query(filesUri(),COLS,
            MediaStore.Files.FileColumns.DISPLAY_NAME+"=? AND "+MediaStore.Files.FileColumns.RELATIVE_PATH+"=?",
            new String[]{name,REL},MediaStore.Files.FileColumns._ID+" ASC")){
            if(c!=null&&c.moveToFirst())return fromCursor(c);
        }catch(Exception e){Log.w(TAG,"find failed",e);}
        return null;
    }

    static byte[] read(Context ctx,Uri uri)throws IOException{
        try(InputStream in=ctx.getContentResolver().openInputStream(uri)){
            if(in==null)throw new IOException("no stream");
            ByteArrayOutputStream bo=new ByteArrayOutputStream(64*1024);
            byte[] b=new byte[16384];int n;
            while((n=in.read(b))!=-1)bo.write(b,0,n);
            return bo.toByteArray();
        }
    }

    static String readUtf8(Context ctx,String name){
        Entry e=find(ctx,name);
        if(e==null)return "";
        try{return new String(read(ctx,e.uri),"UTF-8");}catch(Exception ex){return "";}
    }

    static Uri create(Context ctx,String name,String mime)throws IOException{
        ContentValues v=new ContentValues();
        v.put(MediaStore.Files.FileColumns.DISPLAY_NAME,name);
        v.put(MediaStore.Files.FileColumns.MIME_TYPE,mime);
        v.put(MediaStore.Files.FileColumns.RELATIVE_PATH,Environment.DIRECTORY_DOCUMENTS+"/Transcribe");
        Uri u=ctx.getContentResolver().insert(filesUri(),v);
        if(u==null)throw new IOException("MediaStore insert failed for "+name);
        return u;
    }

    static String mimeFor(String name){return name.endsWith(".srt")?"application/x-subrip":"application/json";}

    /**
     * Crash-safe replace: the complete new content is first written and fsynced to a private
     * staging file (cache dir), then the shared file is truncated and rewritten in one pass and
     * fsynced. If the process dies mid-way, the staging file still holds the full content and
     * {@link #recoverStaged} restores it on next start. Returns the file's Uri.
     */
    static Uri writeFull(Context ctx,String name,Uri known,byte[] data)throws IOException{
        synchronized(LOCK){
            File stage=stagedFile(ctx,name);
            stage.getParentFile().mkdirs();
            try(FileOutputStream f=new FileOutputStream(stage)){f.write(data);f.flush();f.getFD().sync();}
            Uri uri=known;
            if(uri==null){Entry e=find(ctx,name);uri=e!=null?e.uri:create(ctx,name,mimeFor(name));}
            try{writeTruncate(ctx.getContentResolver(),uri,data);}
            catch(IOException|SecurityException|IllegalStateException first){
                // known uri may have been deleted externally: look up / recreate once
                Entry e=find(ctx,name);
                Uri again=e!=null?e.uri:create(ctx,name,mimeFor(name));
                writeTruncate(ctx.getContentResolver(),again,data);
                uri=again;
            }
            return uri;
        }
    }

    private static void writeTruncate(ContentResolver cr,Uri uri,byte[] data)throws IOException{
        try(ParcelFileDescriptor pfd=cr.openFileDescriptor(uri,"rwt")){
            if(pfd==null)throw new IOException("no fd");
            try(FileOutputStream o=new FileOutputStream(pfd.getFileDescriptor())){
                o.write(data);o.flush();
                try{pfd.getFileDescriptor().sync();}catch(Exception ignored){}
            }
        }
    }

    static File stagedFile(Context ctx,String name){return new File(new File(ctx.getCacheDir(),"sessions"),name+".staged");}

    static boolean delete(Context ctx,String name){
        boolean ok=true;
        synchronized(LOCK){
            for(Entry e:findAll(ctx,name)){
                try{ok&=ctx.getContentResolver().delete(e.uri,null,null)>0;}catch(Exception ex){ok=false;}
            }
            stagedFile(ctx,name).delete();
        }
        return ok;
    }

    private static List<Entry> findAll(Context ctx,String name){
        ArrayList<Entry> out=new ArrayList<>();
        try(Cursor c=ctx.getContentResolver().query(filesUri(),COLS,
            MediaStore.Files.FileColumns.DISPLAY_NAME+"=? AND "+MediaStore.Files.FileColumns.RELATIVE_PATH+"=?",new String[]{name,REL},null)){
            if(c!=null)while(c.moveToNext())out.add(fromCursor(c));
        }catch(Exception e){}
        return out;
    }

    // ---------------------------------------------------------------- migration / recovery

    static int segmentCount(byte[] data){
        try{
            JSONArray a=new JSONObject(new String(data,"UTF-8")).optJSONArray("segments");
            return a==null?0:a.length();
        }catch(Exception e){return -1;}
    }

    /** Segments (json) or size (other) as comparable completeness, -1 if unreadable. */
    private static long completeness(String name,byte[] data){
        return name.endsWith(".json")?segmentCount(data):data.length;
    }

    /** Result counters: moved, replaced (app-dir copy was more complete), duplicatesDropped, failed. */
    static int[] migrate(Context ctx){
        int moved=0,replaced=0,dropped=0,failed=0;
        synchronized(LOCK){
            File dir=ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS);
            File[] all=dir==null?null:dir.listFiles();
            if(all!=null)for(File src:all){
                String name=src.getName();
                if(!src.isFile())continue;
                if(name.endsWith(".tmp")){src.delete();continue;}
                if(!name.endsWith(".json")&&!name.endsWith(".srt"))continue;
                try{
                    byte[] data=java.nio.file.Files.readAllBytes(src.toPath());
                    Entry t=find(ctx,name);
                    boolean write=false,isReplace=false;
                    if(t==null)write=true;
                    else{
                        byte[] cur=null;
                        try{cur=read(ctx,t.uri);}catch(Exception ignored){}
                        long a=completeness(name,data),b=cur==null?-1:completeness(name,cur);
                        if(a>b){write=true;isReplace=true;}
                    }
                    if(write){
                        if(name.endsWith(".json")&&segmentCount(data)<0)throw new IOException("source not parseable");
                        Uri u=writeFullNoStage(ctx,name,t==null?null:t.uri,data);
                        byte[] back=read(ctx,u);
                        if(!java.util.Arrays.equals(back,data))throw new IOException("verify mismatch");
                        if(isReplace)replaced++;else moved++;
                    }else dropped++;
                    if(!src.delete())throw new IOException("could not delete original");
                }catch(Exception e){failed++;Log.w(TAG,"migrate failed for "+name,e);}
            }
            // Recover a session whose last shared write may have been interrupted.
            File sdir=new File(ctx.getCacheDir(),"sessions");
            File[] staged=sdir.listFiles();
            if(staged!=null)for(File s:staged){
                String n=s.getName();
                if(!n.endsWith(".staged")){s.delete();continue;}
                String name=n.substring(0,n.length()-7);
                try{
                    byte[] data=java.nio.file.Files.readAllBytes(s.toPath());
                    Entry t=find(ctx,name);
                    long a=completeness(name,data),b=-1;
                    if(t!=null)try{b=completeness(name,read(ctx,t.uri));}catch(Exception ignored){}
                    if(t!=null&&b<0&&a>=0){writeFullNoStage(ctx,name,t==null?null:t.uri,data);replaced++;Log.i(TAG,"recovered staged "+name);}
                    if(System.currentTimeMillis()-s.lastModified()>24L*3600*1000)s.delete();
                }catch(Exception e){Log.w(TAG,"staged recovery failed "+name,e);}
            }
        }
        Log.i(TAG,"migration moved="+moved+" replaced="+replaced+" duplicatesDropped="+dropped+" failed="+failed);
        return new int[]{moved,replaced,dropped,failed};
    }

    private static Uri writeFullNoStage(Context ctx,String name,Uri known,byte[] data)throws IOException{
        Uri uri=known!=null?known:create(ctx,name,mimeFor(name));
        writeTruncate(ctx.getContentResolver(),uri,data);
        return uri;
    }
}
