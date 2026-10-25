package se.svahnen.transcribe;

import android.app.*;
import android.content.*;
import android.os.*;
import android.media.*;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.net.Uri;
import android.provider.MediaStore;
import android.content.ContentValues;
import android.content.pm.ServiceInfo;
import android.util.Log;
import androidx.core.app.NotificationCompat;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingManager;
import org.vosk.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.*;
import java.util.*;
import java.util.regex.*;
import java.util.concurrent.*;

public class TranscriptionService extends Service {
    private static final String CH="transcribe";
    private static final int NOTIFY=7;
    private static final long MAX_SESSION_MS=24L*60L*60L*1000L;
    private volatile boolean running;
    private Thread worker;
    private Model svModel, enModel;
    private String locale="auto";
    private String modelMode="realtime";
    private String inputFileUri;
    private boolean speakerDiarizationEnabled;
    private SpeakerChunkLabeler speakerLabeler;
    private boolean speakerLabelsUsed;
    private int speakerCount;
    private int speakerLabelRecycles;
    private File json;
    private String sessionStatus="active";
    private Uri publicJson;
    private final ArrayList<JsonSegment> jsonSegments=new ArrayList<>();
    private int seq=0;
    private long lastSrtEnd=0;
    private String lastTranscriptKey="";
    private String lastTranscriptText="";
    private long lastTranscriptEnd=0;
    private long sessionStart;
    private long nextSessionMidnightEpochMs;
    private String sessionCompletionReason="";
    private volatile boolean inferenceBusy;
    // Absolute wall-clock metadata for consumers that need to map the
    // Vibe-compatible relative segment offsets back to local date/time.
    private String sessionStartedAtLocal="";
    private String sessionStartedAtTimezone="";
    // Capture-quality counters are written into the session JSON. Dropped
    // words can never be known exactly because the audio was not decoded, so
    // the JSON stores both the raw dropped duration and a clearly labelled
    // words-per-second estimate.
    private long droppedQueueChunks;
    private long droppedQueueAudioMs;
    private long estimatedDroppedWords;
    private long weakVadChunks;
    private long noSpeechChunks;
    private long processedChunks;
    private long recognizedWords;
    private long speakerProcessedChunks;
    private long speakerInferenceMs;
    private long speakerMaxInferenceMs;
    private AutomaticGainControl agc;
    private NoiseSuppressor noiseSuppressor;
    private boolean micSilenced;
    private volatile AudioRecord activeRecorder;
    private PowerManager powerManager;
    private volatile boolean thermalPauseInference;
    private long thermalPauseStartedMs;
    private long thermalPausedMs;
    private long thermalPauseEvents;
    private int maxThermalStatus;
    private float maxBatteryTemperatureC;
    private float maxSkinTemperatureC;
    private float maxCpuTemperatureC;
    private long lastThermalCheckMs;

    private void beginSessionClock(){
        sessionStart=System.currentTimeMillis();
        Date started=new Date(sessionStart);
        sessionStartedAtLocal=new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX",Locale.US).format(started);
        sessionStartedAtTimezone=TimeZone.getDefault().getID();
        Calendar nextMidnight=Calendar.getInstance();
        nextMidnight.setTimeInMillis(sessionStart);
        nextMidnight.add(Calendar.DAY_OF_YEAR,1);
        nextMidnight.set(Calendar.HOUR_OF_DAY,0);
        nextMidnight.set(Calendar.MINUTE,0);
        nextMidnight.set(Calendar.SECOND,0);
        nextMidnight.set(Calendar.MILLISECOND,0);
        nextSessionMidnightEpochMs=nextMidnight.getTimeInMillis();
    }

    private String installedVersionName(){
        try{return getPackageManager().getPackageInfo(getPackageName(),0).versionName;}
        catch(Exception ignored){return "unknown";}
    }

    private long installedVersionCode(){
        try{
            android.content.pm.PackageInfo info=getPackageManager().getPackageInfo(getPackageName(),0);
            return info.getLongVersionCode();
        }catch(Exception ignored){return -1;}
    }

    private boolean sessionBoundaryReached(){
        return sessionStart>0 && (System.currentTimeMillis()-sessionStart>=MAX_SESSION_MS
            || (nextSessionMidnightEpochMs>0&&System.currentTimeMillis()>=nextSessionMidnightEpochMs));
    }

    @Override public void onCreate(){
        super.onCreate();
        active=this;
        new Thread(()->{try{SessionStore.migrate(this);}catch(Throwable t){Log.w("TranscribeStore","migrate",t);}},"session-migrate").start();
        powerManager=(PowerManager)getSystemService(POWER_SERVICE);
        getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel(CH,"Transkribering",NotificationManager.IMPORTANCE_LOW));
    }

    @Override public int onStartCommand(Intent i,int flags,int id){
        SharedPreferences settings=getSharedPreferences("settings",MODE_PRIVATE);
        if(i!=null&&i.hasExtra("locale")){
            locale=i.getStringExtra("locale");
            settings.edit().putString("locale",locale).apply();
        } else locale=settings.getString("locale",locale);
        if(i!=null&&i.hasExtra("model_mode")){
            modelMode=i.getStringExtra("model_mode");
            settings.edit().putString("model_mode",modelMode).apply();
        } else modelMode=settings.getString("model_mode","quality");
        speakerDiarizationEnabled=settings.getBoolean("speaker_diarization",false);
        // A legacy "small" value is redirected to the explicit quality mode;
        // the UI keeps it out of the all-day path because its throughput is
        // not suitable for continuous live speech.
        if("small".equals(modelMode)){
            modelMode="quality_full";
            settings.edit().putString("model_mode",modelMode).apply();
        }
        if(i!=null&&i.hasExtra("file_uri")){
            inputFileUri=i.getStringExtra("file_uri");
            settings.edit().putString("file_uri",inputFileUri).apply();
        } else if(inputFileUri==null && settings.contains("file_uri")) inputFileUri=settings.getString("file_uri",null);
        settings.edit().putBoolean("capture_running",true).apply();
        boolean fileMode=inputFileUri!=null&&!inputFileUri.isEmpty();
        Notification n=new NotificationCompat.Builder(this,CH)
            .setContentTitle(fileMode?"Transcribe bearbetar fil":"Transcribe lyssnar")
            .setContentText(fileMode?"Lokal filtranskribering":"Lokal svenska + English • automatisk växling")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true).build();
        if(Build.VERSION.SDK_INT>=29) startForeground(NOTIFY,n,fileMode?ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC:ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        else startForeground(NOTIFY,n);
        if(!running){
            running=true;
            File whisperFile=selectWhisperFile();
            boolean sherpaAvailable="sherpa".equals(modelMode)&&selectSherpaModel().exists()&&selectSherpaTokens().exists();
            boolean krokoAvailable="kroko".equals(modelMode)&&selectKrokoModelRoot().exists();
            worker=new Thread("vosk".equals(modelMode)?this::runVosk:
                fileMode&&whisperFile.exists()?this::runFileWhisper:
                "kroko".equals(modelMode)&&krokoAvailable?this::runWhisper:
                "sherpa".equals(modelMode)&&sherpaAvailable?this::runWhisper:
                whisperFile.exists()?this::runWhisper:this::runVosk);
            worker.start();
        }
        return fileMode?START_NOT_STICKY:START_STICKY;
    }

    /** Human-readable but collision-proof session names for local JSON sessions. */
    private String newSessionName(String suffix){
        String stamp=new SimpleDateFormat("yyyyMMdd-HHmmss-SSS",Locale.US).format(new Date());
        String nonce=UUID.randomUUID().toString().substring(0,8);
        return "session-"+stamp+"-"+nonce+(suffix==null?"":suffix);
    }

    private void runWhisper(){
        TranscriptEngine engine=null;
        AudioRecord ar=null;
        ExecutorService infer=Executors.newSingleThreadExecutor();
        // Keep enough audio buffered for short CPU spikes.  The old capacity of
        // two chunks could silently discard speech when Whisper took longer than
        // one chunk to decode, which is especially visible in long meetings.
        // A cold Whisper graph can take tens of seconds on this handset.
        // Keep a bounded in-memory runway while the first real window is
        // decoded; audio is never persisted to storage.
        int queueCapacity=32;
        BlockingQueue<WhisperChunk> queue=new ArrayBlockingQueue<>(queueCapacity);
        try{
            File modelFile=selectWhisperFile();
            if("sherpa".equals(modelMode)){
                File sherpaModel=selectSherpaModel();
                File sherpaTokens=selectSherpaTokens();
                broadcast("STATUS","Laddar Omnilingual CTC • "+sherpaModel.getName());
                engine=SherpaEngine.Companion.open(sherpaModel,sherpaTokens,4);
            } else if("kroko".equals(modelMode)){
                File root=selectKrokoModelRoot();
                broadcast("STATUS","Laddar språkstyrd Kroko SV + EN…");
                engine=KrokoEngine.Companion.open(root,2);
            } else {
                broadcast("STATUS","Laddar Whisper multilingual • "+modelFile.getName());
                engine=WhisperEngine.Companion.open(this,modelFile.getAbsolutePath(),"realtime".equals(modelMode));
            }
            if(speakerDiarizationEnabled){
                speakerLabeler=SpeakerChunkLabeler.open(this);
                if(speakerLabeler==null){
                    speakerDiarizationEnabled=false;
                    broadcast("STATUS","Talaridentifiering saknar modeller • kör utan Person-etiketter");
                } else broadcast("STATUS","Laddar experimentell talaridentifiering • max 10 personer…");
            }
            beginSessionClock();
            String sessionName=newSessionName("");
            json=SessionStore.virtual(sessionName+".json");publicJson=null;
            sessionStatus="active";
            sessionCompletionReason="";
            jsonSegments.clear();
            speakerLabelsUsed=false;
            speakerCount=0;
            speakerLabelRecycles=0;
            speakerProcessedChunks=0;
            speakerInferenceMs=0;
            speakerMaxInferenceMs=0;
            publicJson=null;
            lastSrtEnd=0;
            lastTranscriptKey="";
            lastTranscriptText="";
            lastTranscriptEnd=0;
            resetQualityCounters();
            try{writeJson();}catch(Exception ignored){}
            int min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
            ar=createRecorder(Math.max(64000,min*2));
            activeRecorder=ar;
            ar.startRecording();
            final TranscriptEngine activeEngine=engine;
            infer.submit(()->{
                String[] lastStableLanguage={"sv"};
                int chunksSinceLanguageProbe=0;
                try{
                    while(running || !queue.isEmpty()){
                        WhisperChunk c=queue.poll(500,TimeUnit.MILLISECONDS);
                        if(c==null) continue;
                        inferenceBusy=true;
                        try{
                        // Do not keep burning CPU while Android reports severe
                        // thermal pressure. The capture loop remains alive,
                        // but this in-memory chunk is intentionally dropped so
                        // latency cannot grow without bound during cooling.
                        if(thermalPauseRequired()){
                            recordDroppedChunk(c);
                            continue;
                        }
                        // Whisper may invent a sentence when a very weak noise
                        // burst starts a chunk. Require a little more evidence
                        // before spending CPU and writing SRT.
                        // A single quiet transient must not wake Whisper and
                        // invent a sentence during long silence. Require
                        // roughly one second of stable evidence, or a clearly
                        // strong onset for a quiet speaker.
                        boolean probableSpeech=(c.strongBlocks>=5
                            && c.peakVoiceRms>=c.startThreshold*1.25)
                            || (c.strongBlocks>=3 && c.peakVoiceRms>=c.startThreshold*1.5)
                            || c.peakVoiceRms>=c.startThreshold*2.2;
                        if(!probableSpeech){
                            weakVadChunks++;
                            Log.i("TranscribeVAD","discard weak chunk start="+c.startMs
                                +" end="+c.endMs+" strongBlocks="+c.strongBlocks
                                +" peakVoice="+Math.round(c.peakVoiceRms)
                                +" threshold="+Math.round(c.startThreshold));
                            continue;
                        }
                        broadcast("PARTIAL","Bearbetar multilingualt tal…");
                        File wav=new File(getCacheDir(),"whisper-live.wav");
                        writeWav(wav,c.samples);
                        long inferStart=System.currentTimeMillis();
                        // Whisper supports an explicit language prompt. Probe with
                        // auto periodically so a Swedish/English switch can be
                        // noticed, then keep the next windows constrained to the
                        // last verified language. Omnilingual CTC has no language
                        // prompt; its language argument is intentionally ignored.
                        String requestedLanguage="sherpa".equals(modelMode)||"kroko".equals(modelMode)||chunksSinceLanguageProbe>=2
                            ?"auto":lastStableLanguage[0];
                        if(!"sherpa".equals(modelMode)&&!"kroko".equals(modelMode)) chunksSinceLanguageProbe++;
                        else chunksSinceLanguageProbe=0;
                        WhisperDecoded decoded=activeEngine.transcribeDetailed(wav,requestedLanguage);
                        processedChunks++;
                        if(!hasSpeechEvidence(decoded)){
                            noSpeechChunks++;
                            Log.i("WhisperVAD","discarded Whisper no-speech result text="
                                +String.valueOf(decoded==null?"":decoded.getText()).replace('\n',' ').trim());
                            wav.delete();
                            continue;
                        }
                        String text=cleanTranscription(decoded.getText());
                        String correctionLanguage=(!"sherpa".equals(modelMode)&&!"kroko".equals(modelMode)
                            && (needsLanguageRetry(text)||unsupportedLanguageText(decoded.getDetectedLanguage(),text)))
                            ?lastStableLanguage[0]:null;
                        if(correctionLanguage!=null){
                            WhisperDecoded correctedDecoded=activeEngine.transcribeDetailed(wav,correctionLanguage);
                            String corrected=cleanTranscription(correctedDecoded.getText());
                            // Auto-detection can produce a fluent-looking loop of the same
                            // phrase, especially on Swedish speech. Only replace the first
                            // pass when the forced-language pass is at least as healthy.
                            if(textQuality(corrected,correctionLanguage) >= textQuality(text,correctionLanguage)
                                || (hasRepeatedPhrase(text) && !hasRepeatedPhrase(corrected)))
                            { text=corrected; decoded=correctedDecoded; }
                        }
                        String stable=stableLanguage(text);
                        if(stable!=null) lastStableLanguage[0]=stable;
                        String backend="sherpa".equals(modelMode)?"omnilingual":"kroko".equals(modelMode)?"kroko":"whisper";
                        Log.i("TranscriptTiming","backend="+backend
                            +" language="+requestedLanguage+" chunkMs="+(c.endMs-c.startMs)
                            +" inferenceMs="+(System.currentTimeMillis()-inferStart)+" chars="+text.length());
                        wav.delete();
                        Integer speaker=null;
                        if(!text.isEmpty()&&speakerLabeler!=null){
                            long speakerStart=System.currentTimeMillis();
                            try{speaker=speakerLabeler.assign(c.samples);}catch(Exception e){
                                Log.w("SpeakerDiarization","disabled after embedding error",e);
                                speakerLabeler.release(); speakerLabeler=null; speakerDiarizationEnabled=false;
                                broadcast("STATUS","Talaridentifiering pausad • transkribering fortsätter");
                            }
                            long speakerMs=System.currentTimeMillis()-speakerStart;
                            speakerProcessedChunks++;
                            speakerLabelRecycles=speakerLabeler==null? speakerLabelRecycles : speakerLabeler.recycledLabels();
                            speakerInferenceMs+=speakerMs;
                            speakerMaxInferenceMs=Math.max(speakerMaxInferenceMs,speakerMs);
                            Log.i("SpeakerTiming","embeddingMs="+speakerMs
                                +" chunkMs="+(c.endMs-c.startMs)
                                +" speaker="+(speaker==null?"unknown":speaker+1)
                                +" count="+(speakerLabeler==null?0:speakerLabeler.numSpeakers()));
                        }
                        if(speaker!=null){
                            speakerLabelsUsed=true;
                            speakerCount=Math.max(speakerCount,speakerLabeler==null?speaker+1:speakerLabeler.numSpeakers());
                        }
                        if(!text.isEmpty()) appendDecoded(decoded,c.startMs,c.endMs,text,speaker,c.sessionEpochMs);
                        }finally{inferenceBusy=false;}
                    }
                }catch(Exception e){
                    if(running) broadcast("STATUS","Whisper-fel: "+(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage()));
                }
            });
            short[] samples=new short[3200];
            ArrayList<Short> active=new ArrayList<>();
            ArrayDeque<Short> preRoll=new ArrayDeque<>();
            final int preRollSamples=16000*800/1000;
            double noiseRms=120.0; int noiseChunks=0; int loudBlocks=0; boolean speechSeen=false;
            int strongBlocks=0; double peakVoiceRms=0.0; double startThreshold=85.0;
            double prevInput=0.0, highPass=0.0;
            long chunkStart=0,lastVoice=0,lastUi=0;
            // Pause-based cutting: 100 ms level frames of the active chunk, a
            // minimum-tracking noise floor and a decaying speech peak. A pause
            // is judged against these, not against the start gate, so a TV or
            // a fan raising the floor does not hide the gaps between phrases.
            final int frameSamples=1600;
            ArrayList<Float> frames=new ArrayList<>();
            double floorLvl=50.0, speechLvl=0.0;
            // Give the multilingual base model more linguistic context.
            // Short cuts split sentences too often and hurt mixed-language
            // accuracy. Silence still closes a chunk early.
            // Kroko gets more context to avoid chopping sentence starts and
            // ends. Its measured ~2.5 s/12 s throughput leaves headroom for
            // this older handset while keeping live delay moderate. The
            // experimental speaker mode deliberately uses short windows so a
            // turn change is less likely to be hidden inside one label.
            // Tiny is the only model that has returned within a minute on
            // this handset. Use shorter windows for its realtime profile so
            // the queue can recover instead of accumulating an 8-second
            // latency tail; quality mode keeps its separate 8-second path.
            final int maxChunkSamples="realtime".equals(modelMode)?16000*4
                :"kroko".equals(modelMode)?(speakerDiarizationEnabled?16000*6:16000*12):16000*8;
            long lastMicStateCheck=0;
            boolean queueDropWarned=false;
            broadcast("STATUS","Lyssnar • "+("sherpa".equals(modelMode)
                ?"Omnilingual SV + EN-policy":"kroko".equals(modelMode)?"Kroko SV + EN":"Whisper låst till SV + EN"));
            while(running){
                int n=ar.read(samples,0,samples.length); if(n<=0) continue;
                double energy=0, voiceEnergy=0;
                double[] frameEnergy=new double[2]; int[] frameCount=new int[2];
                for(int k=0;k<n;k++){
                    double v=samples[k]; energy+=v*v;
                    double hp=v-prevInput+0.96*highPass; prevInput=v; highPass=hp;
                    voiceEnergy+=hp*hp;
                    int fi=Math.min(1,k/frameSamples); frameEnergy[fi]+=hp*hp; frameCount[fi]++;
                }
                float[] frameLvl=new float[2]; int frameN=0;
                for(int f=0;f<2;f++){
                    if(frameCount[f]==0) continue;
                    double lvl=Math.sqrt(frameEnergy[f]/frameCount[f]);
                    frameLvl[frameN++]=(float)lvl;
                    floorLvl=lvl<floorLvl?lvl:floorLvl*1.0035;
                    floorLvl=Math.max(floorLvl,2.0);
                    if(speechSeen) speechLvl=lvl>speechLvl?lvl:speechLvl*0.995;
                }
                double rms=Math.sqrt(energy/Math.max(1,n));
                double voiceRms=Math.sqrt(voiceEnergy/Math.max(1,n));
                if(nowForAudio(sessionStart)-lastMicStateCheck>1500){
                    boolean silenced=isMicrophoneSilenced();
                    if(silenced!=micSilenced){
                        micSilenced=silenced;
                        broadcast("STATUS",silenced
                            ?"Mikrofon pausad av telefonsamtal eller annan inspelare"
                            :"Mikrofon tillbaka • fortsätter lyssna");
                    }
                    lastMicStateCheck=nowForAudio(sessionStart);
                }
                if(micSilenced){
                    active.clear(); preRoll.clear(); speechSeen=false; loudBlocks=0;
                    continue;
                }
                double calibrationLimit=Math.max(90.0,noiseRms*2.0+40.0);
                if(!speechSeen&&noiseChunks<30&&voiceRms<calibrationLimit){noiseRms=(noiseRms*noiseChunks+voiceRms)/(noiseChunks+1);noiseChunks++;}
                // Start quickly on quiet speech, while still adapting to the room noise.
                // The old hard floor of 900 RMS was too high for a phone playing speech
                // from a nearby device and made activation feel delayed.
                // Sensitive to quiet speech while tracking a moving room/car noise floor.
                // Use contrast against the live noise floor, not a large fixed
                // absolute gate. The handset's speech path can put ordinary
                // nearby speech only slightly above its measured floor.
                // The OnePlus microphone reports far-field speech at a much
                // lower RMS than a desktop microphone. A 35-point floor made
                // normal conversation wait for someone to speak loudly. Keep
                // a small absolute floor, then scale with the live noise
                // floor so road/fan noise still raises the gate naturally.
                // Keep the start gate a little farther above a very quiet
                // noise floor. With the old 18-point floor, slow room-noise
                // drift could start a false chunk at voiceRms ~22 after a
                // long silence. The continuation gate remains lower so quiet
                // syllables inside real speech are not chopped.
                double threshold=Math.max(24.0,noiseRms*1.20+8.0);
                // Once a chunk has started, keep quiet syllables inside it. A
                // lower continuation threshold avoids chopping normal speech
                // into many tiny files without making silence start a chunk.
                double continueThreshold=Math.max(13.0,noiseRms*1.03+4.0);
                long now=System.currentTimeMillis()-sessionStart;
                if(sessionBoundaryReached()&&!speechSeen&&active.isEmpty()&&queue.isEmpty()&&!inferenceBusy){
                    rotateWhisperJsonSession();
                    now=System.currentTimeMillis()-sessionStart;
                }
                // In a car or other noisy room, useful speech may not cross a
                // high absolute gate even though it is clearly above the
                // current noise floor. Keep both tests conservative and still
                // require three consecutive blocks before starting.
                boolean aboveSpeechGate=voiceRms>threshold
                    || (voiceRms>35.0 && voiceRms>noiseRms+20.0);
                if(aboveSpeechGate){
                    loudBlocks=Math.min(3,loudBlocks+1);
                    if(!speechSeen && loudBlocks>=3){
                        chunkStart=Math.max(0,now-preRollSamples*1000L/16000L);
                        active.addAll(preRoll);
                        frames.clear();
                        speechLvl=Math.max(speechLvl,voiceRms);
                        speechSeen=true;
                        lastVoice=now;
                        strongBlocks=3;
                        peakVoiceRms=voiceRms;
                        startThreshold=threshold;
                        Log.i("TranscribeVAD","start now="+now+" voice="+Math.round(voiceRms)+" threshold="+Math.round(threshold));
                    }
                    else if(speechSeen){
                        lastVoice=now;
                        strongBlocks++;
                        peakVoiceRms=Math.max(peakVoiceRms,voiceRms);
                    }
                } else if(speechSeen && voiceRms>continueThreshold){
                    lastVoice=now;
                    peakVoiceRms=Math.max(peakVoiceRms,voiceRms);
                } else if(!speechSeen) loudBlocks=Math.max(0,loudBlocks-1);
                if(!speechSeen && voiceRms<threshold*0.9)
                    noiseRms=noiseRms*0.98+voiceRms*0.02;
                if(speechSeen){
                    for(int k=0;k<n;k++) active.add(samples[k]);
                    for(int f=0;f<frameN;f++) frames.add(frameLvl[f]);
                } else {
                    for(int k=0;k<n;k++) preRoll.addLast(samples[k]);
                    while(preRoll.size()>preRollSamples) preRoll.removeFirst();
                }
                // Cut at a pause (>=400 ms clearly below the speech level, judged
                // against the tracked floor), once the chunk is long enough for
                // Kroko to have context. Fixed 12 s cuts used to land inside
                // sentences and language switches because the only silence rule
                // was a 1.8 s hangover, longer than most pauses between phrases.
                final int pauseFrames=6;
                final int minPauseChunk=16000*5/2;
                // The pause level scales with the recent speech peak and the
                // noise floor, so it is the same at every volume: 3 % of the
                // speech peak (-30 dB), never below 2.5x the floor. Far-field
                // speech (peak 30-50, floor ~6) is held at 2.5x the floor so
                // quiet syllables do not count as pauses; close loud speech
                // (peak 1000+) gets a level well above room reverb and breath.
                double pauseThr=Math.max(floorLvl*2.5,speechLvl*0.03);
                boolean pauseNow=false;
                if(speechSeen && strongBlocks>=3 && speechLvl>=2.5*floorLvl && frames.size()>=pauseFrames && active.size()>=minPauseChunk){
                    pauseNow=true;
                    for(int f=frames.size()-pauseFrames;f<frames.size();f++) if(frames.get(f)>=pauseThr){pauseNow=false;break;}
                }
                boolean end=speechSeen && (pauseNow||(now-lastVoice>1800 && (active.size()>=16000*4||strongBlocks==0))||(active.size()>=maxChunkSamples));
                if(end){
                    boolean maxed=active.size()>=maxChunkSamples && now-lastVoice<=1800;
                    // Continuous speech reached the limit: cut at the quietest
                    // 300 ms of the last 3 s if it is a real dip, else hard cut.
                    int cutSample=active.size();
                    int cutFrame=-1;
                    if(maxed && "kroko".equals(modelMode)){
                        double bestMean=Double.MAX_VALUE;
                        for(int j=Math.max(0,frames.size()-30);j+3<=frames.size();j++){
                            double m=(frames.get(j)+frames.get(j+1)+frames.get(j+2))/3.0;
                            if(m<bestMean){bestMean=m;cutFrame=j;}
                        }
                        if(cutFrame>=0 && bestMean<0.5*speechLvl)
                            cutSample=active.size()-(frames.size()-cutFrame)*frameSamples+frameSamples+frameSamples/2;
                        else cutFrame=-1;
                    }
                    short[] chunk=new short[cutSample]; for(int k=0;k<chunk.length;k++)chunk[k]=active.get(k);
                    long chunkEndMs=now-(long)(active.size()-cutSample)*1000L/16000L;
                        WhisperChunk next=new WhisperChunk(chunk,chunkStart,chunkEndMs,strongBlocks,peakVoiceRms,startThreshold,sessionStart);
                        if(!queue.offer(next)){
                        // Never let a long meeting grow an unbounded latency
                        // tail. The base model is slower than continuous speech
                        // on this handset, so keep the newest audio and discard
                        // the oldest queued block when the bounded queue fills.
                        WhisperChunk skipped=queue.poll();
                        boolean accepted=queue.offer(next);
                        if(skipped!=null) recordDroppedChunk(skipped);
                        if(!accepted) recordDroppedChunk(next);
                        Log.w("WhisperQueue","backpressure; droppedOldest="
                            +(skipped==null?"none":skipped.startMs+"-"+skipped.endMs)
                            +" acceptedNewest="+accepted);
                        if(!queueDropWarned){
                            queueDropWarned=true;
                            broadcast("STATUS","CPU:n hinner inte med allt tal — senast ljud prioriteras; välj Snabb realtid för kontinuerligt tal");
                        }
                    }
                    short[] overlapTail=null;
                    if(cutFrame>=0){
                        // Quiet cut: the rest of the dip starts the next chunk.
                        int restSamples=active.size()-cutSample;
                        overlapTail=new short[restSamples];
                        for(int k=0;k<restSamples;k++) overlapTail[k]=active.get(cutSample+k);
                        ArrayList<Float> restFrames=new ArrayList<>(frames.subList(Math.min(frames.size(),cutFrame+2),frames.size()));
                        frames=restFrames;
                    } else if(maxed && "kroko".equals(modelMode)){
                        // Preserve the final 800 ms when continuous speech is
                        // cut at the 12-second limit. This gives the next
                        // hypothesis enough acoustic context for a word that
                        // straddles the boundary, without retaining raw audio
                        // beyond the in-memory active window.
                        int overlapSamples=Math.min(active.size(),16000*800/1000);
                        overlapTail=new short[overlapSamples];
                        for(int k=0;k<overlapSamples;k++)
                            overlapTail[k]=active.get(active.size()-overlapSamples+k);
                    }
                    active.clear(); preRoll.clear(); loudBlocks=0;
                    if(cutFrame<0) frames.clear();
                    if(maxed){
                        // Continuous speech: immediately begin the next chunk.
                        // Waiting for two more VAD blocks here loses the first
                        // 400 ms of every chunk and hurts realtime continuity.
                        if(overlapTail!=null){
                            for(short sample:overlapTail) active.add(sample);
                            chunkStart=Math.max(0,now-overlapTail.length*1000L/16000L);
                        } else chunkStart=now;
                        speechSeen=true;
                        lastVoice=now;
                        strongBlocks=0; peakVoiceRms=0.0; startThreshold=threshold;
                    } else if(pauseNow){
                        // Pause cut: keep listening and seed the next chunk with
                        // the last 600 ms, so the first word after the pause is
                        // never lost to start detection (quiet speech crosses
                        // the start gate late). If nothing follows, the chunk
                        // is closed after 1.8 s with no strong blocks and
                        // dropped as a weak chunk.
                        int tail=Math.min(active.size(),16000*600/1000);
                        for(int k=0;k<tail;k++) active.add(chunk[chunk.length-tail+k]);
                        chunkStart=Math.max(0,now-tail*1000L/16000L);
                        speechSeen=true;
                        lastVoice=now;
                        strongBlocks=0; peakVoiceRms=0.0; startThreshold=threshold;
                    } else {
                        speechSeen=false;
                        strongBlocks=0; peakVoiceRms=0.0; startThreshold=85.0;
                    }
                }
                if(now-lastUi>500){
                    broadcast("PARTIAL",speechSeen?"Lyssnar…":"Paus — väntar på tal"); lastUi=now;
                }
                if(now%5000<220) Log.i("TranscribeVAD","rms="+Math.round(rms)+" voice="+Math.round(voiceRms)+" noise="+Math.round(noiseRms)+" threshold="+Math.round(threshold)+" speech="+speechSeen);
            }
        }catch(Exception e){
            // Stopping the foreground service interrupts the audio loop. That is
            // an expected shutdown, not a Whisper failure (and e.getMessage()
            // is commonly null for InterruptedException).
            if(running) broadcast("STATUS","Whisper-fel: "+(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage()));
        }
        finally{
            releaseAudioEffects();
            if(ar!=null)try{ar.stop();ar.release();}catch(Exception ignored){}
            activeRecorder=null;
            if(!running){
                // Preserve the chunk currently being decoded, but discard an
                // old backlog so STOPPA remains responsive in small mode.
                queue.clear();
                infer.shutdown();
                try{
                    if(!infer.awaitTermination("small".equals(modelMode)?45:25,TimeUnit.SECONDS)) infer.shutdownNow();
                }catch(InterruptedException e){
                    Thread.currentThread().interrupt();
                    infer.shutdownNow();
                }
            }else infer.shutdownNow();
            sessionStatus=running?"interrupted":"completed";
            try{writeJson();}catch(Exception ignored){}
            if(engine!=null)try{engine.close();}catch(Exception ignored){}
            if(speakerLabeler!=null){speakerLabeler.release();speakerLabeler=null;}
            if(!running) stopSelf();
        }
    }

    private static final class WhisperChunk{
        final short[] samples; final long startMs,endMs,sessionEpochMs;
        final int strongBlocks; final double peakVoiceRms,startThreshold;
        WhisperChunk(short[] s,long start,long end,int strong,double peak,double threshold,long epoch){
            samples=s;startMs=start;endMs=end;strongBlocks=strong;peakVoiceRms=peak;startThreshold=threshold;sessionEpochMs=epoch;
        }
    }

    private synchronized void resetQualityCounters(){
        droppedQueueChunks=0; droppedQueueAudioMs=0; estimatedDroppedWords=0;
        weakVadChunks=0; noSpeechChunks=0; processedChunks=0; recognizedWords=0;
        thermalPausedMs=0; thermalPauseEvents=0; maxThermalStatus=0;
        maxBatteryTemperatureC=0; maxSkinTemperatureC=0; maxCpuTemperatureC=0;
        thermalPauseInference=false;
        thermalPauseStartedMs=0; lastThermalCheckMs=0;
    }

    /**
     * Thermal governor for all-day capture. Android's thermal status is the
     * primary signal; the OnePlus 7T Pro also exposes a skin-therm sysfs
     * sensor that is more useful than the public status on this handset.
     * Severe status, skin >=40 C, CPU >=90 C, or battery >=43 C pauses native
     * inference. Resume is hysteretic so the worker does not flap around a
     * threshold while the phone is cooling.
     */
    private boolean thermalPauseRequired(){
        long now=System.currentTimeMillis();
        if(now-lastThermalCheckMs<2000) return thermalPauseInference;
        lastThermalCheckMs=now;
        int status=PowerManager.THERMAL_STATUS_NONE;
        if(Build.VERSION.SDK_INT>=29 && powerManager!=null){
            try{ status=powerManager.getCurrentThermalStatus(); }catch(Exception ignored){}
        }
        float batteryC=readBatteryTemperatureC();
        ThermalReadings readings=readThermalZones();
        if(status>maxThermalStatus) maxThermalStatus=status;
        if(batteryC>maxBatteryTemperatureC) maxBatteryTemperatureC=batteryC;
        if(readings.skinC>maxSkinTemperatureC) maxSkinTemperatureC=readings.skinC;
        if(readings.cpuC>maxCpuTemperatureC) maxCpuTemperatureC=readings.cpuC;
        boolean hotEnough=status>=PowerManager.THERMAL_STATUS_SEVERE
            || batteryC>=43.0f || readings.skinC>=40.0f || readings.cpuC>=90.0f;
        boolean coolEnough=status<=PowerManager.THERMAL_STATUS_LIGHT
            && (batteryC<=0 || batteryC<=40.5f)
            && (readings.skinC<=0 || readings.skinC<=37.0f)
            && (readings.cpuC<=0 || readings.cpuC<=75.0f);
        if(!thermalPauseInference && hotEnough){
            thermalPauseInference=true;
            thermalPauseStartedMs=now;
            thermalPauseEvents++;
            broadcast("STATUS","Värme pausade Whisper • kyler ned telefonen");
            Log.w("TranscribeThermal","pause status="+status+" batteryC="+batteryC
                +" skinC="+readings.skinC+" cpuC="+readings.cpuC);
        } else if(thermalPauseInference && coolEnough){
            thermalPauseInference=false;
            if(thermalPauseStartedMs>0) thermalPausedMs+=Math.max(0,now-thermalPauseStartedMs);
            thermalPauseStartedMs=0;
            broadcast("STATUS","Telefonen svalare • återupptar Whisper");
            Log.i("TranscribeThermal","resume status="+status+" batteryC="+batteryC
                +" skinC="+readings.skinC+" cpuC="+readings.cpuC);
        }
        return thermalPauseInference;
    }

    private float readBatteryTemperatureC(){
        try{
            Intent battery=registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if(battery==null) return 0;
            int tenths=battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,Integer.MIN_VALUE);
            return tenths==Integer.MIN_VALUE?0:tenths/10.0f;
        }catch(Exception ignored){ return 0; }
    }

    private static final class ThermalReadings{
        final float skinC,cpuC;
        ThermalReadings(float skin,float cpu){skinC=skin;cpuC=cpu;}
    }

    /** Read the vendor sensors without a privileged thermal-service API. */
    private ThermalReadings readThermalZones(){
        float skin=0,cpu=0;
        try{
            File root=new File("/sys/class/thermal");
            File[] zones=root.listFiles();
            if(zones!=null) for(File zone:zones){
                if(!zone.getName().startsWith("thermal_zone")) continue;
                String type=readSmallFile(new File(zone,"type")).toLowerCase(Locale.ROOT);
                String raw=readSmallFile(new File(zone,"temp"));
                if(type.isEmpty()||raw.isEmpty()) continue;
                float value=Float.parseFloat(raw.trim());
                // Qualcomm exposes most thermal sensors in milli-degrees.
                if(Math.abs(value)>200) value/=1000.0f;
                if(type.contains("skin-therm")) skin=Math.max(skin,value);
                if(type.startsWith("cpu-")&&type.endsWith("-usr")) cpu=Math.max(cpu,value);
            }
        }catch(Exception ignored){}
        return new ThermalReadings(skin,cpu);
    }

    private String readSmallFile(File file){
        try(BufferedReader r=new BufferedReader(new FileReader(file))){
            String line=r.readLine(); return line==null?"":line;
        }catch(Exception ignored){ return ""; }
    }

    private synchronized long totalThermalPausedMs(){
        long total=thermalPausedMs;
        if(thermalPauseInference && thermalPauseStartedMs>0)
            total+=Math.max(0,System.currentTimeMillis()-thermalPauseStartedMs);
        return total;
    }

    private synchronized void recordDroppedChunk(WhisperChunk chunk){
        if(chunk==null) return;
        long duration=Math.max(0,chunk.endMs-chunk.startMs);
        droppedQueueChunks++;
        droppedQueueAudioMs+=duration;
        // Conversational Swedish/English speech is commonly about 2–3 words
        // per second. Keep this as an estimate, while preserving the exact
        // dropped duration for a later, better estimator.
        estimatedDroppedWords+=Math.max(1,Math.round(duration/1000.0*2.4));
    }

    private File selectWhisperFile(){
        String[] names="small".equals(modelMode)
            ? new String[]{"ggml-small-q5_1.bin","ggml-base-q5_1.bin","ggml-base.bin","ggml-tiny-q8_0.bin","ggml-tiny-q5_1.bin","ggml-tiny.bin"}
            : "quality_full".equals(modelMode)
            // Medium-q5 never returned from the first imported window on this
            // handset within the benchmark timebox. Prefer small-q5 for a
            // usable high-quality file path; medium remains an explicit
            // fallback for stronger Android devices that carry the model.
            ? new String[]{"ggml-small-q5_1.bin","ggml-medium-q5_0.bin","ggml-base.bin","ggml-base-q5_1.bin","ggml-tiny-q8_0.bin","ggml-tiny-q5_1.bin","ggml-tiny.bin"}
            : "quality".equals(modelMode)
            // Base-q8 was the best completed acoustic benchmark on this
            // handset. Keep q5 as a fallback for lower-memory devices.
            ? new String[]{"ggml-base-q8_0.bin","ggml-base-q5_1.bin","ggml-base.bin","ggml-small-q5_1.bin","ggml-tiny-q8_0.bin","ggml-tiny-q5_1.bin","ggml-tiny.bin"}
            : new String[]{"ggml-tiny-q5_1.bin","ggml-tiny-q8_0.bin","ggml-base.bin","ggml-tiny.bin"};
        for(String name:names){
            File f=new File(getExternalFilesDir(null),"models/"+name);
            if(f.exists()) return f;
        }
        return new File(getExternalFilesDir(null),"models/ggml-tiny-q8_0.bin");
    }

    private File selectSherpaModel(){
        return new File(getExternalFilesDir(null),"models/omnilingual/model.int8.onnx");
    }

    private File selectSherpaTokens(){
        return new File(getExternalFilesDir(null),"models/omnilingual/tokens.txt");
    }

    private File selectKrokoModelRoot(){
        return new File(getExternalFilesDir(null),"models/kroko");
    }

    /** Prefer the normal microphone path; it preserves more far-field level on
     * this OnePlus than VOICE_RECOGNITION, then fall back to processed input. */
    private AudioRecord createRecorder(int bufferSize) throws IOException{
        int[] sources=Build.VERSION.SDK_INT>=24
            ? new int[]{MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.UNPROCESSED}
            : new int[]{MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION};
        for(int source:sources){
            AudioRecord candidate=null;
            try{
                candidate=new AudioRecord(source,16000,AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,bufferSize);
                if(candidate.getState()==AudioRecord.STATE_INITIALIZED){
                    enableAudioEffects(candidate);
                    Log.i("TranscribeAudio","source="+source+" initialized");
                    return candidate;
                }
            }catch(Exception ignored){}
            if(candidate!=null) try{candidate.release();}catch(Exception ignored){}
        }
        throw new IOException("Ingen kompatibel mikrofonkälla");
    }

    private void enableAudioEffects(AudioRecord recorder){
        int session=recorder.getAudioSessionId();
        try{
            if(AutomaticGainControl.isAvailable()){
                agc=AutomaticGainControl.create(session);
                if(agc!=null) agc.setEnabled(true);
            }
        }catch(Exception e){ Log.i("TranscribeAudio","AGC unavailable"); }
        try{
            if(NoiseSuppressor.isAvailable()){
                noiseSuppressor=NoiseSuppressor.create(session);
                if(noiseSuppressor!=null) noiseSuppressor.setEnabled(true);
            }
        }catch(Exception e){ Log.i("TranscribeAudio","NS unavailable"); }
    }

    private void releaseAudioEffects(){
        try{if(agc!=null)agc.release();}catch(Exception ignored){}
        try{if(noiseSuppressor!=null)noiseSuppressor.release();}catch(Exception ignored){}
        agc=null; noiseSuppressor=null;
    }

    private long nowForAudio(long started){ return System.currentTimeMillis()-started; }

    /** Android may keep AudioRecord alive while returning silence to us. */
    private boolean isMicrophoneSilenced(){
        if(Build.VERSION.SDK_INT<29) return false;
        try{
            AudioManager am=(AudioManager)getSystemService(AUDIO_SERVICE);
            for(AudioRecordingConfiguration c:am.getActiveRecordingConfigurations())
                if(c.getClientAudioSource()==MediaRecorder.AudioSource.MIC
                    ||c.getClientAudioSource()==MediaRecorder.AudioSource.VOICE_RECOGNITION
                    ||c.getClientAudioSource()==MediaRecorder.AudioSource.UNPROCESSED)
                    if(c.isClientSilenced()) return true;
        }catch(Exception ignored){}
        return false;
    }

    private void writeWav(File file,short[] samples)throws IOException{
        int dataLen=samples.length*2;
        // Remove only very low-frequency rumble before measuring/applying
        // gain. This helps in a car and keeps speech from being
        // under-amplified by road or desk vibration.
        short[] filtered=new short[samples.length];
        double previous=0.0,highPass=0.0;
        double energy=0,peak=0;
        for(int i=0;i<samples.length;i++){
            double input=samples[i];
            double hp=input-previous+0.98*highPass;
            previous=input; highPass=hp;
            int value=(int)Math.round(Math.max(-32768.0,Math.min(32767.0,hp)));
            filtered[i]=(short)value;
            double v=Math.abs((double)value);
            energy+=v*v;
            if(v>peak) peak=v;
        }
        double rms=Math.sqrt(energy/Math.max(1,samples.length));
        // Voice-recognition input on this handset can be extremely quiet when
        // speech comes from a nearby PC speaker. Raise quiet chunks into a
        // useful Whisper range, then apply a hard peak limit so this does not
        // turn into clipped audio. VAD and timestamps still use raw samples.
        double gain=rms>1.0?Math.min(100.0,4800.0/rms):1.0;
        if(peak*gain>30000.0) gain=30000.0/Math.max(peak,1.0);
        Log.i("WhisperGain","rms="+Math.round(rms)+" peak="+Math.round(peak)+" gain="+String.format(Locale.US,"%.2f",gain));
        try(FileOutputStream out=new FileOutputStream(file)){
            out.write(new byte[]{'R','I','F','F'}); writeInt(out,36+dataLen); out.write(new byte[]{'W','A','V','E','f','m','t',' '});
            writeInt(out,16); writeShort(out,(short)1); writeShort(out,(short)1); writeInt(out,16000); writeInt(out,32000); writeShort(out,(short)2); writeShort(out,(short)16);
            out.write(new byte[]{'d','a','t','a'}); writeInt(out,dataLen);
            for(short s:filtered){
                int amplified=(int)Math.round(s*gain);
                if(amplified>32767) amplified=32767;
                if(amplified<-32768) amplified=-32768;
                writeShort(out,(short)amplified);
            }
        }
    }

    /**
     * Whisper can occasionally hallucinate a phrase repeatedly when a chunk
     * contains weak/noisy speech. Preserve normal repetitions, but collapse a
     * clearly pathological repeated phrase before writing the SRT.
     */
    private boolean hasSpeechEvidence(WhisperDecoded decoded){
        if(decoded==null||decoded.getSegments()==null||decoded.getSegments().isEmpty()) return false;
        boolean hasText=false, probableSpeech=false;
        float maxNoSpeech=0f;
        for(WhisperSegmentText segment:decoded.getSegments()){
            if(segment.getText()!=null&&!segment.getText().trim().isEmpty()) hasText=true;
            maxNoSpeech=Math.max(maxNoSpeech,segment.getNoSpeechProb());
            if(segment.getNoSpeechProb()<0.45f) probableSpeech=true;
        }
        if(hasText&&!probableSpeech) Log.i("WhisperVAD","all segments no_speech_prob="+maxNoSpeech);
        return hasText&&probableSpeech;
    }

    private String cleanTranscription(String text){
        if(text==null) return "";
        // Omnilingual CTC sometimes emits a Swedish-like word with Icelandic,
        // Norwegian or accent glyphs (for example "børar"/"práta"). This is
        // a conservative orthography cleanup only: it does not invent words,
        // translate, or replace the raw acoustic result with an LLM guess.
        text=normalizeLocaleGlyphs(text);
        // ASR backends sometimes emit non-speech annotations such as
        // "[ Inaudible Remark ]", "(no audio)", or "[ MUSIC ]". The old
        // filter only matched compact square-bracket labels and consequently
        // leaked these annotations into JSON/SRT and the live preview.
        text=stripNonSpeechMarkers(text);
        if(text.isEmpty()) return "";
        // The multilingual model can emit non-speech glyphs for an isolated
        // weak/noisy file window. This app accepts Swedish and English only;
        // drop a cue that contains no Latin/Swedish letters before it reaches
        // SRT/JSON or the live preview.
        if(!text.matches("(?s).*?[A-Za-zÅÄÖåäö].*")) return "";
        if(text.isEmpty()) return "";
        String[] words=text.split("\\s+");
        if(words.length<8) return text;
        for(int n=Math.min(6,words.length/3);n>=2;n--){
            for(int start=0;start+n*3<=words.length;start++){
                int repeats=1;
                while(start+(repeats+1)*n<=words.length && sameWords(words,start,start+repeats*n,n)) repeats++;
                if(repeats>=3){
                    StringBuilder out=new StringBuilder();
                    for(int i=0;i<words.length;i++){
                        if(i==start){
                            if(out.length()>0) out.append(' ');
                            for(int j=0;j<n;j++){if(j>0)out.append(' ');out.append(words[start+j]);}
                            i=start+repeats*n-1;
                        } else { if(out.length()>0)out.append(' ');out.append(words[i]); }
                    }
                    return out.toString().trim();
                }
            }
        }
        return text;
    }

    /** Remove known ASR non-speech annotations without deleting normal spoken
     * parenthetical phrases. Keep this list deliberately explicit: a generic
     * parenthesis stripper would destroy useful transcript content. */
    private String stripNonSpeechMarkers(String text){
        if(text==null||text.isEmpty())return "";
        String markerBody="(?:"
            +"blank\\s+audio|no\\s+(?:audio|sound|speech|voice)(?:\\s+(?:detected|present))?|"
            +"sound\\s+(?:not\\s+detected|not\\s+heard)|nothing\\s+heard|not\\s+audible|"
            +"no\\s+audible\\s+(?:audio|speech)|"
            +"inaudible(?:\\s+(?:remark|comment|speech|audio))?|"
            +"unintelligible(?:\\s+(?:remark|comment|speech|audio))?|"
            +"silence|noise|background\\s+noise|music|m[uú]sica|ambient|footsteps|laughter|"
            +"laughs?|gasp(?:s)?|sigh(?:s)?|applause|clapping|typing|tap|keyboard|key[_ ]press|breathing|"
            +"coughing|door|beep|ringing|traffic|motor|"
            +"inget\\s+(?:ljud|tal|hörs|hörbart\\s+ljud)|inget\\s+ljud\\s+(?:hört|upptäckt)|"
            +"ingen\\s+(?:hörbar\\s+)?(?:röst|tal)|"
            +"tyst(?:nad)?|ohörbart|ohörbar(?:\\s+(?:kommentar|tal))?|ej\\s+hörbart|"
            +"brus|bakgrundsbrus|musik|fotsteg|skratt|applåder|skrivljud|andning|"
            +"hostning|dörr|pip|ringsignal|"
            +"tyst\\s+(?:under|i)\\s+(?:denna|den\\s+här)\\s+inspelning(?:en)?"
            +")";
        String marker="(?iu)(?:[\\[\\(]\\s*[.\\-_*~#]*\\s*"+markerBody
            +"\\s*[.\\-_*~#]*\\s*[\\]\\)]|\\*\\s*(?:"
            +"laughs?|laughter|gasp(?:s)?|sigh(?:s)?|breathing|coughing|"
            +"skratt|skratt(?:ar)?|andning|hostning"
            +")\\s*\\*)";
        String cleaned=text.replaceAll(marker," ").replaceAll("\\s+"," ").trim();
        // Truncated "(... tyst under denna insp" family (no closing bracket,
        // cut mid-word). Needs the explicit "tyst under denna" lead, so normal
        // speech such as "var tyst en stund" is never touched. Only the
        // annotation is removed; any real speech after it survives.
        String truncated="(?iu)(?:[\\[\\(]\\s*[.\\u2026\\-_*~#]*\\s*)?tyst\\s+(?:under|i)\\s+(?:denna|den\\s+h\\u00e4r)\\s*(?:in\\p{L}{0,12})?\\s*[.\\u2026\\-_*~#]*\\s*[\\]\\)]?";
        cleaned=cleaned.replaceAll(truncated," ").replaceAll("\\s+"," ").trim();
        // A cue that is only a bracket/ellipsis-led prefix of a known
        // non-speech phrase ("(... tyst", "(\u2026 tystn") is dropped.
        String lead=text.trim();
        if(lead.matches("(?s)^[\\[\\(\\u2026.].*")){
            String core=lead.replaceAll("(?iu)^[\\s\\[\\(.\\u2026\\-_*~#]+","")
                .replaceAll("(?iu)[\\s\\]\\).\\u2026\\-_*~#]+$","").toLowerCase(Locale.ROOT);
            if(core.length()>=4){
                String[] phrases={"tyst under denna inspelning","tyst under denna inspelningen","tyst i denna inspelning",
                    "tystnad","inget ljud","inget tal","ingen r\u00f6st","ohörbart","applåder","skratt","musik",
                    "blank audio","no audio","no sound","silence","music","inaudible"};
                for(String ph:phrases) if(ph.startsWith(core)) return "";
            }
        }
        // Some decoders emit a truncated annotation such as
        // "(... tyst under denna inspelning..." without the closing ')'.
        // Only treat it as a marker when the entire cue consists of this
        // explicit non-speech phrase.
        String standalone="(?iu)^\\s*[\\[\\(]?\\s*[.\\-_*~#]*\\s*"+markerBody
            +"\\s*[.\\-_*~#]*\\s*[\\]\\)]?\\s*$";
        // A bare spoken "Tyst."/"Tystnad" is real speech; only bracketed forms are annotations.
        boolean bareTyst=text.trim().matches("(?iu)^tyst(?:nad)?\\s*[.!?]*$");
        if(!bareTyst&&text.matches(standalone))return "";
        if(cleaned.matches("(?s)^[\\s\\[\\]\\(\\){}.,!?;:'\"-]*$"))return "";
        return cleaned;
    }

    private String normalizeLocaleGlyphs(String text){
        return text
            .replace('á','a').replace('à','a').replace('â','a')
            .replace('Á','A').replace('À','A').replace('Â','A')
            .replace('é','e').replace('è','e').replace('ê','e')
            .replace('É','E').replace('È','E').replace('Ê','E')
            .replace('í','i').replace('ì','i').replace('î','i')
            .replace('Í','I').replace('Ì','I').replace('Î','I')
            .replace('ó','o').replace('ò','o').replace('ô','o')
            .replace('Ó','O').replace('Ò','O').replace('Ô','O')
            .replace('ú','u').replace('ù','u').replace('û','u')
            .replace('Ú','U').replace('Ù','U').replace('Û','U')
            .replace('ý','y').replace('ÿ','y').replace('Ý','Y')
            .replace('ø','ö').replace('Ø','Ö').replace('æ','ä').replace('Æ','Ä')
            .replace('œ','ö').replace('Œ','Ö').replace('ð','d').replace('Ð','D')
            .replace('þ','t').replace('Þ','T');
    }

    private void appendDecoded(WhisperDecoded decoded,long chunkStart,long chunkEnd,String fallback,Integer speaker,long sourceSessionStart){
        boolean wrote=false;
        List<WhisperSegmentText> segments=decoded.getSegments();
        if(segments!=null) for(WhisperSegmentText segment:segments){
            String text=cleanTranscription(segment.getText());
            if(text.isEmpty()) continue;
            long start=chunkStart+Math.max(0,segment.getStartMs());
            long end=chunkStart+Math.max(segment.getStartMs()+1,segment.getEndMs());
            start=Math.min(start,chunkEnd);
            end=Math.min(Math.max(start+1,end),chunkEnd);
            appendAt(text,start,end,speaker,sourceSessionStart);
            wrote=true;
        }
        if(!wrote&&!fallback.isEmpty()) appendAt(fallback,chunkStart,chunkEnd,speaker,sourceSessionStart);
    }

    private boolean sameWords(String[] words,int a,int b,int n){
        for(int i=0;i<n;i++) if(!words[a+i].equalsIgnoreCase(words[b+i])) return false;
        return true;
    }

    private boolean suspiciousLanguage(String text){
        if(text==null||text.trim().split("\\s+").length<4) return false;
        return languageScore(text,"sv")==0 && languageScore(text,"en")==0;
    }

    private boolean needsLanguageRetry(String text){
        if(suspiciousLanguage(text)) return true;
        return hasRepeatedPhrase(text);
    }

    private boolean isSwedishEnglish(String language){
        return "sv".equalsIgnoreCase(language)||"en".equalsIgnoreCase(language);
    }

    private boolean unsupportedLanguageText(String language,String text){
        if(isSwedishEnglish(language)||text==null) return false;
        return text.trim().split("\\s+").length>=4;
    }

    private boolean hasRepeatedPhrase(String text){
        if(text==null) return false;
        String cleaned=text.toLowerCase(Locale.ROOT).replaceAll("[^a-zåäö' ]"," ").trim();
        if(cleaned.isEmpty()) return false;
        String[] words=cleaned.split("\\s+");
        if(words.length<8) return false;
        // Require at least four repeated words. This catches Whisper loops without
        // treating ordinary constructions such as "jag jag" as corruption.
        for(int n=Math.min(6,words.length/2);n>=2;n--){
            for(int start=0;start+n*2<=words.length;start++){
                if(sameWords(words,start,start+n,n)){
                    int repeated=n;
                    int next=start+n;
                    while(next+n<=words.length && sameWords(words,start,next,n)){
                        repeated+=n;
                        next+=n;
                    }
                    if(repeated>=4) return true;
                }
            }
        }
        return false;
    }

    private int textQuality(String text,String language){
        if(text==null||text.trim().isEmpty()) return Integer.MIN_VALUE/4;
        String[] words=text.trim().split("\\s+");
        int score=languageScore(text,language)*3;
        score+=Math.min(6,words.length/8);
        if(hasRepeatedPhrase(text)) score-=12;
        return score;
    }

    private String stableLanguage(String text){
        int sv=languageScore(text,"sv"), en=languageScore(text,"en");
        if(sv>=2 && sv>en) return "sv";
        if(en>=2 && en>sv) return "en";
        return null;
    }

    private int languageScore(String text,String language){
        String[] words=text.toLowerCase(Locale.ROOT).replaceAll("[^a-zåäö' ]"," ").split("\\s+");
        String[] markers="sv".equals(language)
            ? new String[]{"och","det","är","att","jag","du","vi","den","som","en","ett","inte","för","med","på","till","ska","kan","här","där","svenska","hela","dagen","kommer","måste","väldigt","nu"}
            : new String[]{"the","and","is","to","i","you","we","it","a","an","not","for","with","on","this","that","will","can","here","there","speaking","english","works","just","see","my","name","looking","forward","program","goodbye"};
        int score=0;
        for(String w:words) for(String marker:markers) if(w.equals(marker)){score++;break;}
        return score;
    }
    private void writeInt(OutputStream o,int v)throws IOException{ o.write(v&255);o.write((v>>8)&255);o.write((v>>16)&255);o.write((v>>24)&255); }
    private void writeShort(OutputStream o,short v)throws IOException{ o.write(v&255);o.write((v>>8)&255); }

    /** Batch path for an existing M4A/WAV/MP3 selected from the Android file picker. */
    private void runFileWhisper(){
        WhisperEngine engine=null; MediaExtractor extractor=null; MediaCodec decoder=null;
        try{
            File modelFile=selectWhisperFile();
            broadcast("STATUS","Laddar Whisper för ljudfil • "+modelFile.getName());
            engine=WhisperEngine.Companion.open(this,modelFile.getAbsolutePath(),false);
            beginSessionClock();
            String sessionName=newSessionName("-import");
            json=SessionStore.virtual(sessionName+".json");publicJson=null;
            sessionStatus="active"; sessionCompletionReason=""; jsonSegments.clear(); lastSrtEnd=0; lastTranscriptKey=""; lastTranscriptText=""; lastTranscriptEnd=0; resetQualityCounters();
            try{writeJson();}catch(Exception ignored){}

            extractor=new MediaExtractor();
            extractor.setDataSource(this,Uri.parse(inputFileUri),null);
            int track=-1;
            for(int i=0;i<extractor.getTrackCount();i++){
                MediaFormat f=extractor.getTrackFormat(i);
                String trackMime=f.getString(MediaFormat.KEY_MIME);
                if(trackMime!=null&&trackMime.startsWith("audio/")){track=i;break;}
            }
            if(track<0) throw new IOException("Ingen ljudkanal hittades");
            extractor.selectTrack(track);
            MediaFormat format=extractor.getTrackFormat(track);
            String mime=format.getString(MediaFormat.KEY_MIME);
            int inputRate=format.containsKey(MediaFormat.KEY_SAMPLE_RATE)?format.getInteger(MediaFormat.KEY_SAMPLE_RATE):16000;
            int channels=format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)?Math.max(1,format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)):1;
            // Some AAC packets in phone recordings are just over 1 KiB. Asking
            // MediaCodec for a larger input buffer avoids a boundary exception
            // on OxygenOS when readSampleData() fills the decoder queue.
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,Math.max(1024*1024,
                format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)?format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE):0));
            decoder=MediaCodec.createDecoderByType(mime); decoder.configure(format,null,null,0); decoder.start();
            broadcast("STATUS","Avkodar ljudfil • "+inputRate+" Hz / "+channels+" kanaler");

            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            PcmResampler resampler=new PcmResampler(inputRate);
            ArrayList<Short> pending=new ArrayList<>();
            FileVad vad=new FileVad();
            long decodedSamples=0;
            boolean inputDone=false,outputDone=false;
            int idleAfterInput=0;
            int emptyInputReads=0;
            long inputFinishedAt=0;
            String[] lastStableLanguage={"sv"};
            while(running&&!outputDone){
                if(inputDone && inputFinishedAt>0 && System.currentTimeMillis()-inputFinishedAt>20000){
                    outputDone=true;
                    break;
                }
                if(!inputDone){
                    int in=decoder.dequeueInputBuffer(10000);
                    if(in>=0){
                        ByteBuffer input=decoder.getInputBuffer(in);
                        if(input==null) continue;
                        input.clear(); int size=extractor.readSampleData(input,0);
                        if(size<=0){
                            if(++emptyInputReads>=3){
                                decoder.queueInputBuffer(in,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone=true;inputFinishedAt=System.currentTimeMillis();
                            } else {
                                extractor.advance();
                                decoder.queueInputBuffer(in,0,0,0,0);
                            }
                        } else {
                            emptyInputReads=0;
                            long pts=extractor.getSampleTime();decoder.queueInputBuffer(in,0,size,Math.max(0,pts),0);extractor.advance();
                        }
                    }
                }
                int out=decoder.dequeueOutputBuffer(info,10000);
                if(out==MediaCodec.INFO_TRY_AGAIN_LATER){
                    // A few OxygenOS AAC decoders fail to emit the final EOS
                    // callback. Do not leave a file-import foreground service
                    // spinning forever after all input has been consumed.
                    if(inputDone && ++idleAfterInput>=3) outputDone=true;
                    continue;
                }
                if(out==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                if(out<0) continue;
                idleAfterInput=0;
                ByteBuffer output=decoder.getOutputBuffer(out);
                if(output!=null&&info.size>0&&(info.flags&MediaCodec.BUFFER_FLAG_CODEC_CONFIG)==0){
                    output.position(info.offset);output.limit(info.offset+info.size);
                    int frameBytes=Math.max(2,channels*2);
                    int frames=output.remaining()/frameBytes; short[] mono=new short[frames];
                    for(int f=0;f<frames;f++){
                        int sum=0;for(int c=0;c<channels;c++)sum+=output.order(ByteOrder.LITTLE_ENDIAN).getShort();
                        mono[f]=(short)(sum/channels);
                    }
                    resampler.process(mono,pending);
                    while(pending.size()>=3200){
                        short[] data=takeSamples(pending,3200);
                        vad.accept(data,decodedSamples,engine,lastStableLanguage);
                        decodedSamples+=data.length;
                    }
                }
                decoder.releaseOutputBuffer(out,false);
                if((info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0)outputDone=true;
            }
            resampler.finish(pending);
            if(!pending.isEmpty()){ short[] data=takeSamples(pending,pending.size()); vad.accept(data,decodedSamples,engine,lastStableLanguage); decodedSamples+=data.length; }
            vad.finish(decodedSamples,engine,lastStableLanguage);
            broadcast("STATUS","Fil klar • sparad lokalt");
        }catch(Exception e){
            if(running) broadcast("STATUS","Filfel: "+(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage()));
        }finally{
            if(decoder!=null)try{decoder.stop();decoder.release();}catch(Exception ignored){}
            if(extractor!=null)try{extractor.release();}catch(Exception ignored){}
            sessionStatus="completed";
            running=false;
            try{writeJson();}catch(Exception ignored){}
            if(engine!=null)try{engine.close();}catch(Exception ignored){}
            inputFileUri=null; getSharedPreferences("settings",MODE_PRIVATE).edit().remove("file_uri").putBoolean("capture_running",false).apply();
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf();
        }
    }

    private short[] takeSamples(ArrayList<Short> source,int count){
        short[] result=new short[count];for(int i=0;i<count;i++)result[i]=source.get(i);source.subList(0,count).clear();return result;
    }

    /** VAD for imported audio: align chunks to actual speech instead of fixed file offsets. */
    private final class FileVad{
        // Keep imported windows aligned with live windows. Longer windows make
        // the small model's CPU cost grow sharply on this handset.
        // File import still needs to feel responsive on the Snapdragon 855.
        // Six seconds keeps enough bilingual context while bounding the
        // first native inference; longer windows did not return in minutes.
        private final int maxChunkSamples=16000*6;
        private final ArrayList<Short> active=new ArrayList<>();
        private final ArrayDeque<Short> preRoll=new ArrayDeque<>();
        private final int preRollSamples=16000*800/1000;
        private double noiseRms=20.0,previous=0,highPass=0,peakVoiceRms=0,startThreshold=85;
        private int noiseBlocks=0,loudBlocks=0,strongBlocks=0;
        private boolean speechSeen=false; private long lastVoiceSample=0,speechStartSample=0;

        void accept(short[] block,long sampleIndex,WhisperEngine engine,String[] language){
            double energy=0,voiceEnergy=0;
            for(short sample:block){double v=sample;energy+=v*v;double hp=v-previous+0.96*highPass;previous=v;highPass=hp;voiceEnergy+=hp*hp;}
            double rms=Math.sqrt(energy/Math.max(1,block.length));
            double voiceRms=Math.sqrt(voiceEnergy/Math.max(1,block.length));
            if(!speechSeen&&noiseBlocks<10){noiseRms=(noiseRms*noiseBlocks+voiceRms)/(noiseBlocks+1);noiseBlocks++;}
            // Imported recordings can contain a quiet speaker or a language
            // switch. Keep file VAD more sensitive than live VAD and let the
            // multilingual model decide whether a weak window contains words.
            double threshold=Math.max(12.0,noiseRms*1.08+4.0);
            double continueThreshold=Math.max(9.0,noiseRms*1.02+2.0);
            boolean above=voiceRms>threshold||(voiceRms>20.0&&voiceRms>noiseRms+8.0);
            if(above){
                loudBlocks=Math.min(3,loudBlocks+1);
                if(!speechSeen&&loudBlocks>=3){
                    speechStartSample=Math.max(0,sampleIndex-preRollSamples);active.addAll(preRoll);speechSeen=true;
                    lastVoiceSample=sampleIndex;strongBlocks=3;peakVoiceRms=voiceRms;startThreshold=threshold;
                }else if(speechSeen){lastVoiceSample=sampleIndex+block.length;strongBlocks++;peakVoiceRms=Math.max(peakVoiceRms,voiceRms);}
            }else if(speechSeen&&voiceRms>continueThreshold){lastVoiceSample=sampleIndex+block.length;peakVoiceRms=Math.max(peakVoiceRms,voiceRms);}
            else if(!speechSeen)loudBlocks=Math.max(0,loudBlocks-1);
            if(!speechSeen&&voiceRms<threshold*0.9)noiseRms=noiseRms*0.98+voiceRms*0.02;
            if(speechSeen)for(short sample:block)active.add(sample);
            else{for(short sample:block)preRoll.addLast(sample);while(preRoll.size()>preRollSamples)preRoll.removeFirst();}
            long now=sampleIndex+block.length;
            if(speechSeen&&((now-lastVoiceSample>16000*1800/1000&&active.size()>=16000*2)||active.size()>=maxChunkSamples)){
                boolean maxed=active.size()>=maxChunkSamples&&now-lastVoiceSample<=16000*1800/1000;
                flush(engine,language,Math.min(now,lastVoiceSample+16000*1800/1000));
                if(maxed){speechSeen=true;speechStartSample=now;lastVoiceSample=now;strongBlocks=0;peakVoiceRms=0;active.clear();}
            }
            if(sampleIndex%80000<block.length)Log.i("WhisperFile","rms="+Math.round(rms)+" voice="+Math.round(voiceRms)+" noise="+Math.round(noiseRms)+" gate="+Math.round(threshold));
        }

        void finish(long sampleIndex,WhisperEngine engine,String[] language){
            if(speechSeen&&active.size()>=1600)flush(engine,language,sampleIndex);
        }

        private void flush(WhisperEngine engine,String[] language,long endSample){
            short[] data=new short[active.size()];for(int i=0;i<data.length;i++)data[i]=active.get(i);
            transcribeFileChunk(engine,data,speechStartSample*1000L/16000L,endSample*1000L/16000L,language);
            active.clear();preRoll.clear();speechSeen=false;loudBlocks=0;strongBlocks=0;peakVoiceRms=0;startThreshold=85;
        }
    }

    private void transcribeFileChunk(WhisperEngine engine,short[] samples,long startMs,long endMs,String[] lastStableLanguage){
        double energy=0,peak=0;for(short sample:samples){double v=Math.abs((double)sample);energy+=v*v;peak=Math.max(peak,v);}
        double rms=Math.sqrt(energy/Math.max(1,samples.length));
        if(peak<120||rms<18){Log.i("WhisperFile","skip weak chunk rms="+Math.round(rms));return;}
        try{
            File wav=new File(getCacheDir(),"whisper-file.wav");writeWav(wav,samples);
            WhisperDecoded decoded=engine.transcribeDetailed(wav,"auto");
            processedChunks++;
            if(!hasSpeechEvidence(decoded)){
                noSpeechChunks++;
                Log.i("WhisperVAD","discarded file chunk with high no-speech probability");
                wav.delete();
                return;
            }
            String text=cleanTranscription(decoded.getText());
            String correctionLanguage=(needsLanguageRetry(text)||unsupportedLanguageText(decoded.getDetectedLanguage(),text))?lastStableLanguage[0]:null;
            if(correctionLanguage!=null){
                WhisperDecoded correctedDecoded=engine.transcribeDetailed(wav,correctionLanguage);String corrected=cleanTranscription(correctedDecoded.getText());
                if(textQuality(corrected,correctionLanguage)>=textQuality(text,correctionLanguage)||(hasRepeatedPhrase(text)&&!hasRepeatedPhrase(corrected))){text=corrected;decoded=correctedDecoded;}
            }
            String stable=stableLanguage(text);if(stable!=null)lastStableLanguage[0]=stable;
            if(!text.isEmpty())appendDecoded(decoded,startMs,endMs,text,null,sessionStart);
            wav.delete();
        }catch(Exception e){broadcast("STATUS","Whisper-fel i fil: "+(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage()));}
    }

    /** Streaming linear mono resampler; it keeps only one input buffer between decoder callbacks. */
    private static final class PcmResampler{
        private final double step; private double position; private float[] pending=new float[2]; private int pendingCount;
        PcmResampler(int inputRate){step=Math.max(0.01,inputRate/16000.0);}
        void process(short[] input,ArrayList<Short> out){
            float[] all=new float[pendingCount+input.length];System.arraycopy(pending,0,all,0,pendingCount);
            for(int i=0;i<input.length;i++)all[pendingCount+i]=input[i];
            while(position+1<all.length){int i=(int)position;double frac=position-i;int v=(int)Math.round(all[i]+(all[i+1]-all[i])*frac);out.add((short)Math.max(-32768,Math.min(32767,v)));position+=step;}
            // The last increment can jump beyond the current callback when
            // downsampling (for example 48 kHz -> 16 kHz). Retain the last
            // sample as interpolation context instead of copying from past
            // the end of the decoder buffer.
            int consumed=Math.min((int)Math.floor(position),Math.max(0,all.length-1));
            pendingCount=all.length-consumed;if(pending.length<pendingCount)pending=new float[pendingCount];
            System.arraycopy(all,consumed,pending,0,pendingCount);position-=consumed;
        }
        void finish(ArrayList<Short> out){if(pendingCount>0){out.add((short)Math.round(pending[0]));pendingCount=0;position=0;}}
    }

    private void runVosk(){
        Recognizer svRec=null, enRec=null;
        AudioRecord ar=null;
        try{
            File root=new File(getExternalFilesDir(null),"models");
            File svDir=new File(root,"sv"), enDir=new File(root,"en");
            if(!new File(svDir,"am/final.mdl").exists()) throw new IOException("Svensk modell saknas");
            if(!new File(enDir,"am/final.mdl").exists()) throw new IOException("Engelsk modell saknas");
            broadcast("STATUS","Laddar svensk + engelsk modell…");
            svModel=new Model(svDir.getAbsolutePath());
            enModel=new Model(enDir.getAbsolutePath());
            svRec=new Recognizer(svModel,16000.0f);
            enRec=new Recognizer(enModel,16000.0f);
            beginSessionClock();
            json=SessionStore.virtual(newSessionName("")+".json");publicJson=null;
            int min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
            ar=createRecorder(Math.max(64000,min*2));
            activeRecorder=ar;
            ar.startRecording();
            short[] samples=new short[3200];
            byte[] pcm=new byte[6400];
            long lastUi=0;
            double noiseRms=120.0;
            int noiseChunks=0;
            boolean speechSeen=false;
            broadcast("STATUS","Lyssnar • svenska + English");
            while(running){
                int n=ar.read(samples,0,samples.length);
                if(n<=0) continue;
                double energy=0;
                for(int k=0;k<n;k++){ double v=samples[k]; energy+=v*v; }
                double rms=Math.sqrt(energy/Math.max(1,n));
                if(!speechSeen && noiseChunks<30){
                    noiseRms=(noiseRms*noiseChunks+rms)/(noiseChunks+1);
                    noiseChunks++;
                }
                // The phone's processed voice-recognition source is quiet
                // (ordinary speech is often RMS 40–80), so a fixed 450 RMS
                // gate made the Vosk fallback appear permanently paused.
                double speechThreshold=Math.max(18.0,noiseRms*1.15+6.0);
                if(rms>speechThreshold) speechSeen=true;
                for(int k=0;k<n;k++){ pcm[2*k]=(byte)(samples[k]&255); pcm[2*k+1]=(byte)((samples[k]>>8)&255); }
                boolean svFinal=svRec.acceptWaveForm(pcm,n*2);
                boolean enFinal=enRec.acceptWaveForm(pcm,n*2);
                if(svFinal || enFinal){
                    String text=choose(svRec.getResult(),enRec.getResult(),"text");
                    if(speechSeen && !text.isEmpty()) append(text);
                    speechSeen=false;
                    broadcast("PARTIAL","");
                } else if(System.currentTimeMillis()-lastUi>180){
                    String text=speechSeen?stripNonSpeechMarkers(choose(svRec.getPartialResult(),enRec.getPartialResult(),"partial")):"";
                    broadcast("PARTIAL",text);
                    lastUi=System.currentTimeMillis();
                }
            }
        }catch(Exception e){ broadcast("STATUS","Fel: "+e.getMessage()); }
        finally{
            releaseAudioEffects();
            if(ar!=null) try{ar.stop(); ar.release();}catch(Exception ignored){}
            activeRecorder=null;
            if(svRec!=null) try{svRec.close();}catch(Exception ignored){}
            if(enRec!=null) try{enRec.close();}catch(Exception ignored){}
            if(svModel!=null) try{svModel.close();}catch(Exception ignored){}
            if(enModel!=null) try{enModel.close();}catch(Exception ignored){}
        }
    }

    private String choose(String svJson,String enJson,String key){
        String sv=parse(svJson,key), en=parse(enJson,key);
        if(sv.isEmpty()) return en;
        if(en.isEmpty()) return sv;
        return score(svJson,sv)>score(enJson,en)?sv:en;
    }

    private double score(String json,String text){
        Matcher m=Pattern.compile("\\\"conf\\\"\\s*:\\s*([0-9.]+)").matcher(json==null?"":json);
        double sum=0; int count=0;
        while(m.find()){ try{sum+=Double.parseDouble(m.group(1));count++;}catch(Exception ignored){} }
        return count==0?0.25:sum/count;
    }

    private String parse(String json,String key){
        Matcher m=Pattern.compile("\\\""+key+"\\\"\\s*:\\s*\\\"(.*?)\\\"").matcher(json==null?"":json);
        if(!m.find()) return "";
        return m.group(1).replace("\\\\\"","\\\"").replace("\\\\n"," ").trim();
    }

    /** Finish a long-running JSON session without releasing the audio/model pipeline. */
    private synchronized void rotateWhisperJsonSession(){
        if(json==null)return;
        sessionStatus="completed";
        sessionCompletionReason=(nextSessionMidnightEpochMs>0&&System.currentTimeMillis()>=nextSessionMidnightEpochMs)
            ?"midnight_local":"max_duration_24h";
        try{writeJson();}catch(Exception e){Log.w("TranscribeSession","could not finalize 24h session",e);}
        if(speakerLabeler!=null){speakerLabeler.release();speakerLabeler=null;}
        if(speakerDiarizationEnabled){
            speakerLabeler=SpeakerChunkLabeler.open(this);
            if(speakerLabeler==null){
                speakerDiarizationEnabled=false;
                broadcast("STATUS","Talaridentifiering saknar modeller efter sessionsbyte • fortsätter utan labels");
            }
        }
        beginSessionClock();
        String sessionName=newSessionName("");
        json=SessionStore.virtual(sessionName+".json");publicJson=null;
        sessionStatus="active";
        sessionCompletionReason="";
        jsonSegments.clear();
        speakerLabelsUsed=false;
        speakerCount=0;
        speakerLabelRecycles=0;
        speakerProcessedChunks=0;
        speakerInferenceMs=0;
        speakerMaxInferenceMs=0;
        publicJson=null;
        lastSrtEnd=0;
        lastTranscriptKey="";
        lastTranscriptText="";
        lastTranscriptEnd=0;
        resetQualityCounters();
        try{writeJson();}catch(Exception ignored){}
        broadcast("STATUS","Ny transkriberingssession startad efter 24 timmar");
    }

    private synchronized void append(String text){ appendAt(text,Math.max(0,System.currentTimeMillis()-sessionStart-2500),Math.max(0,System.currentTimeMillis()-sessionStart),null); }
    private synchronized void appendAt(String text,long start,long end){ appendAt(text,start,end,null); }
    private synchronized void appendAt(String text,long start,long end,Integer speaker){ appendAt(text,start,end,speaker,sessionStart); }
    private synchronized void appendAt(String text,long start,long end,Integer speaker,long sourceSessionStart){
        try{
            text=stripNonSpeechMarkers(text);
            text=removeBoundaryOverlap(text);
            if(text.isEmpty()) return;
            long segmentDuration=Math.max(1,end-start);
            if(sourceSessionStart!=0&&sourceSessionStart!=sessionStart){
                // A chunk from just before the 24h boundary may still be queued.
                // Keep it, but rebase it into the new JSON session.
                start=0;
                end=segmentDuration;
            }else if(sessionBoundaryReached()){
                rotateWhisperJsonSession();
                start=0;
                end=segmentDuration;
            }
            // VAD pre-roll and a new speech start can overlap by a few ms.
            // Keep the JSON segment timeline monotonic and non-overlapping.
            String key=text.toLowerCase(Locale.ROOT).replaceAll("[^a-zåäö0-9]+"," ").trim();
            if(key.length()>=12&&key.equals(lastTranscriptKey)&&start-lastTranscriptEnd<=4500) return;
            start=Math.max(0,Math.max(start,lastSrtEnd));
            end=Math.max(start+1,end);
            lastSrtEnd=end;
            if(key.length()>=12){lastTranscriptKey=key;lastTranscriptEnd=end;}
            lastTranscriptText=text;
            seq++;
            String displayText=speaker==null?text:"Person "+(speaker+1)+": "+text;
            jsonSegments.add(new JsonSegment(start/10,end/10,text,speaker));
            recognizedWords+=wordCount(text);
            writeJson();
            broadcast("FINAL",displayText);
        }catch(Exception e){ broadcast("STATUS","Skrivfel: "+e.getMessage()); }
    }

    /** Remove only a clear whole-word suffix/prefix overlap from adjacent
     * hypotheses. A three-word minimum avoids changing ordinary repeated
     * phrases while making the 800 ms continuous-speech context useful. */
    private String removeBoundaryOverlap(String text){
        if(text==null) return "";
        String current=text.trim();
        if(current.isEmpty()||lastTranscriptText==null||lastTranscriptText.trim().isEmpty()) return current;
        String[] previous=lastTranscriptText.trim().split("\\s+");
        String[] next=current.split("\\s+");
        int max=Math.min(6,Math.min(previous.length,next.length));
        for(int count=max;count>=3;count--){
            boolean same=true;
            for(int i=0;i<count;i++){
                String a=previous[previous.length-count+i].toLowerCase(Locale.ROOT).replaceAll("[^a-zåäö0-9']","");
                String b=next[i].toLowerCase(Locale.ROOT).replaceAll("[^a-zåäö0-9']","");
                if(a.isEmpty()||!a.equals(b)){same=false;break;}
            }
            if(same){
                if(count>=next.length) return "";
                StringBuilder out=new StringBuilder();
                for(int i=count;i<next.length;i++){if(out.length()>0)out.append(' ');out.append(next[i]);}
                return out.toString().trim();
            }
        }
        return current;
    }

    /**
     * Lightweight online speaker clustering for the experimental toggle.
     * Sherpa's embedding model gives a voice vector for each speech chunk;
     * the manager keeps at most ten anonymous clusters for this session.
     * This intentionally does not claim name recognition or overlap handling.
     */
    private static final class SpeakerChunkLabeler{
        private static final int MAX_SPEAKERS=10;
        private static final int MAX_PROTOTYPES_PER_SPEAKER=4;
        private final SpeakerEmbeddingExtractor extractor;
        private final SpeakerEmbeddingManager manager;
        private final HashMap<String,Integer> prototypeCounts=new HashMap<>();
        private final HashMap<String,Long> lastSeen=new HashMap<>();
        private long activityTick;
        private int recycledLabels;

        private SpeakerChunkLabeler(SpeakerEmbeddingExtractor ex){extractor=ex;manager=new SpeakerEmbeddingManager(ex.dim());}

        static SpeakerChunkLabeler open(TranscriptionService service){
            File model=new File(service.getExternalFilesDir(null),"models/diarization/embedding.onnx");
            if(!model.isFile()||model.length()<1024*1024)return null;
            try{
                SpeakerEmbeddingExtractorConfig config=new SpeakerEmbeddingExtractorConfig(model.getAbsolutePath(),1,false,"cpu");
                return new SpeakerChunkLabeler(new SpeakerEmbeddingExtractor(null,config));
            }catch(Exception e){
                Log.w("SpeakerDiarization","could not load embedding model",e);
                return null;
            }
        }

        Integer assign(short[] samples){
            if(samples==null||samples.length<16000*2)return null;
            int count=Math.min(samples.length,16000*6);
            int offset=Math.max(0,(samples.length-count)/2);
            float[] waveform=new float[count];
            for(int i=0;i<count;i++)waveform[i]=samples[offset+i]/32768.0f;
            OnlineStream stream=extractor.createStream();
            try{
                stream.acceptWaveform(waveform,16000);
                stream.inputFinished();
                if(!extractor.isReady(stream))return null;
                float[] embedding=extractor.compute(stream);
                if(embedding==null||embedding.length==0)return null;
                // A stricter threshold avoids turning normal room/turn-taking
                // variation into a new person. A few bounded prototypes keep
                // the same anonymous person stable across changing sentences.
                String name=manager.search(embedding,0.62f);
                if(name==null||name.trim().isEmpty()){
                    if(manager.numSpeakers()>=MAX_SPEAKERS){
                        name=leastRecentlyHeard();
                        if(name==null||!manager.remove(name)) return null;
                        prototypeCounts.remove(name);
                        lastSeen.remove(name);
                        recycledLabels++;
                        Log.i("SpeakerDiarization","recycled inactive label="+name);
                    }else name="Person "+(manager.numSpeakers()+1);
                    if(!manager.add(name,embedding))return null;
                    prototypeCounts.put(name,1);
                } else {
                    int used=prototypeCounts.containsKey(name)?prototypeCounts.get(name):1;
                    if(used<MAX_PROTOTYPES_PER_SPEAKER&&manager.add(name,embedding))
                        prototypeCounts.put(name,used+1);
                }
                lastSeen.put(name,++activityTick);
                try{return Integer.parseInt(name.replace("Person ",""))-1;}catch(Exception ignored){return null;}
            }finally{stream.release();}
        }

        private String leastRecentlyHeard(){
            String oldest=null; long oldestTick=Long.MAX_VALUE;
            for(String name:prototypeCounts.keySet()){
                long tick=lastSeen.containsKey(name)?lastSeen.get(name):Long.MIN_VALUE;
                if(oldest==null||tick<oldestTick){oldest=name;oldestTick=tick;}
            }
            return oldest;
        }

        int numSpeakers(){return manager.numSpeakers();}
        int recycledLabels(){return recycledLabels;}
        void release(){manager.release();extractor.release();}
    }

    /** Running service instance, so the history UI can edit the live session in memory. */
    private static volatile TranscriptionService active;

    /** Edit/delete segments of {@code f} if it is the session being written right now.
     * The service rewrites the whole file from jsonSegments on every append, so a
     * file-level edit would be overwritten; instead the edit is applied to the
     * in-memory list under the service lock and persisted by writeJson().
     * Returns -1 if f is not the live session (caller edits the file itself),
     * -2 on write failure, else the number of segments changed. newText[i]==null deletes. */
    static int editLive(File f,long[] start,long[] stop,String[] oldText,String[] newText){
        TranscriptionService s=active;
        return s==null?-1:s.editSegments(f,start,stop,oldText,newText);
    }
    private synchronized int editSegments(File f,long[] start,long[] stop,String[] oldText,String[] newText){
        if(json==null||f==null||!json.getAbsolutePath().equals(f.getAbsolutePath())) return -1;
        int n=0;
        for(int k=0;k<start.length;k++) for(int i=0;i<jsonSegments.size();i++){
            JsonSegment s=jsonSegments.get(i);
            if(s.startCs!=start[k]||s.stopCs!=stop[k]||!s.text.equals(oldText[k])) continue;
            if(newText[k]==null) jsonSegments.remove(i); else jsonSegments.set(i,new JsonSegment(s.startCs,s.stopCs,newText[k],s.speaker));
            n++; break;
        }
        if(n>0) try{ writeJson(); }catch(IOException e){ return -2; }
        return n;
    }

    /** Vibe-compatible JSON: start/stop are centiseconds, speaker is optional. */
    private synchronized void writeJson() throws IOException{
        if(json==null) return;
        StringBuilder out=new StringBuilder(256+jsonSegments.size()*96);
        out.append("{\n  \"app_version\": \"").append(jsonEscape(installedVersionName()))
            .append("\",\n  \"app_version_code\": ").append(installedVersionCode())
            .append(",\n  \"model_mode\": \"").append(jsonEscape(modelMode))
            .append("\",\n  \"status\": \"").append(sessionStatus)
            .append("\",\n  \"started_at_local\": \"").append(jsonEscape(sessionStartedAtLocal))
            .append("\",\n  \"started_at_epoch_ms\": ").append(sessionStart)
            .append(",\n  \"started_at_timezone\": \"").append(jsonEscape(sessionStartedAtTimezone))
            .append("\",\n  \"timestamp_note\": \"segment start/stop are centiseconds from started_at_epoch_ms\"")
            .append(sessionCompletionReason.isEmpty()?"":",\n  \"completion_reason\": \""+jsonEscape(sessionCompletionReason)+"\"")
            .append(",\n  \"processing_time_sec\": ")
            .append(Math.max(0,(System.currentTimeMillis()-sessionStart)/1000L))
            .append(",\n  \"quality\": {\n")
            .append("    \"queue_dropped_chunks\": ").append(droppedQueueChunks)
            .append(",\n    \"queue_dropped_audio_sec\": ").append(String.format(Locale.US,"%.3f",droppedQueueAudioMs/1000.0))
            .append(",\n    \"estimated_dropped_words\": ").append(estimatedDroppedWords)
            .append(",\n    \"estimated_dropped_words_method\": \"dropped_audio_seconds_x_2.4\"")
            .append(",\n    \"weak_vad_chunks\": ").append(weakVadChunks)
            .append(",\n    \"no_speech_chunks\": ").append(noSpeechChunks)
            .append(",\n    \"processed_chunks\": ").append(processedChunks)
            .append(",\n    \"recognized_words\": ").append(recognizedWords)
            .append(",\n    \"thermal_pause_events\": ").append(thermalPauseEvents)
            .append(",\n    \"thermal_paused_sec\": ").append(String.format(Locale.US,"%.3f",totalThermalPausedMs()/1000.0))
            .append(",\n    \"max_thermal_status\": ").append(maxThermalStatus)
            .append(",\n    \"max_battery_temperature_c\": ").append(String.format(Locale.US,"%.1f",maxBatteryTemperatureC))
            .append(",\n    \"max_skin_temperature_c\": ").append(String.format(Locale.US,"%.1f",maxSkinTemperatureC))
            .append(",\n    \"max_cpu_temperature_c\": ").append(String.format(Locale.US,"%.1f",maxCpuTemperatureC))
            .append(",\n    \"speaker_diarization\": ").append(speakerLabelsUsed)
            .append(",\n    \"speaker_count\": ").append(speakerCount)
            .append(",\n    \"speaker_limit\": 10")
            .append(",\n    \"speaker_label_recycles\": ").append(speakerLabelRecycles)
            .append(",\n    \"speaker_processed_chunks\": ").append(speakerProcessedChunks)
            .append(",\n    \"speaker_embedding_ms_total\": ").append(speakerInferenceMs)
            .append(",\n    \"speaker_embedding_ms_max\": ").append(speakerMaxInferenceMs)
            .append("\n  },\n  \"segments\": [\n");
        for(int i=0;i<jsonSegments.size();i++){
            JsonSegment s=jsonSegments.get(i);
            if(i>0) out.append(",\n");
            out.append("    {\"start\":").append(s.startCs)
                .append(",\"stop\":").append(s.stopCs)
                .append(",\"text\":\"").append(jsonEscape(s.text)).append("\"");
            if(s.speaker!=null) out.append(",\"speaker\":").append(s.speaker);
            out.append("}");
        }
        out.append("\n  ]\n}\n");
        publicJson=SessionStore.writeFull(this,json.getName(),publicJson,out.toString().getBytes("UTF-8"));
    }

    private String jsonEscape(String value){
        StringBuilder out=new StringBuilder(value.length()+16);
        for(int i=0;i<value.length();i++){
            char c=value.charAt(i);
            if(c=='\\') out.append("\\\\");
            else if(c=='\"') out.append("\\\"");
            else if(c=='\n') out.append("\\n");
            else if(c=='\r') out.append("\\r");
            else if(c=='\t') out.append("\\t");
            else if(c<0x20) out.append(String.format(Locale.US,"\\u%04x",(int)c));
            else out.append(c);
        }
        return out.toString();
    }

    private int wordCount(String value){
        if(value==null) return 0;
        String trimmed=value.trim();
        if(trimmed.isEmpty()) return 0;
        return trimmed.split("\\s+").length;
    }

    private static final class JsonSegment{
        final long startCs,stopCs; final String text; final Integer speaker;
        JsonSegment(long start,long stop,String value,Integer who){startCs=start;stopCs=stop;text=value;speaker=who;}
    }

    private void broadcast(String type,String text){
        Intent i=new Intent("se.svahnen.transcribe.UPDATE"); i.setPackage(getPackageName());
        i.putExtra("type",type); i.putExtra("text",text==null?"":text); sendBroadcast(i);
    }

    @Override public void onDestroy(){
        if(active==this) active=null;
        running=false;
        getSharedPreferences("settings",MODE_PRIVATE).edit().putBoolean("capture_running",false).apply();
        AudioRecord recorder=activeRecorder;
        if(recorder!=null)try{recorder.stop();}catch(Exception ignored){}
        // Let runWhisper finish the active decode and close its executor.
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent i){ return null; }
}
