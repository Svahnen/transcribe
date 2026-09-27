package se.svahnen.transcribe;

import android.app.AlertDialog;
import android.app.ActivityManager;
import android.app.Dialog;
import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import org.json.*;
import java.io.File;
import java.util.*;

public class MainActivity extends AppCompatActivity {
    private static final int PICK_AUDIO=43;
    private static final int MAX_VISIBLE_CUES=300;
    private static final int MAX_HISTORY_SESSIONS=100;
    private Spinner modelMode;
    private TextView status, live, pageTitle, sessionHint;
    private Button captureToggle;
    private boolean captureRunning;
    private View livePage, historyPage, settingsPage;
    private LinearLayout pageHost;
    private LinearLayout historyList;
    private EditText historySearch;
    private TextView historyResultCount;
    private BroadcastReceiver updates;
    private TextToSpeech tts;
    private final Handler historyHandler=new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService historyExecutor=
        java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ConcurrentHashMap<String,HistoryCacheEntry>
        historyMetaCache=new java.util.concurrent.ConcurrentHashMap<>();
    private int historyRefreshGeneration;
    private final int bg=Color.rgb(12,15,20), panel=Color.rgb(24,29,37), panel2=Color.rgb(31,38,48);
    private final int white=Color.rgb(239,243,247), muted=Color.rgb(151,163,178), accent=Color.rgb(93,190,164);

    @Override public void onCreate(Bundle b){
        super.onCreate(b); getWindow().setStatusBarColor(bg); getWindow().setNavigationBarColor(bg);
        SharedPreferences sp=getSharedPreferences("settings",MODE_PRIVATE);
        // Speaker-ID was useful for experiments but was too unstable and
        // expensive for the overnight baseline. Preserve the toggle for
        // future A/B tests while making the first 0.10.52 run explicitly off.
        if(!sp.getBoolean("speaker_toggle_reviewed_0_10_52",false)){
            sp.edit().putBoolean("speaker_diarization",false)
                .putBoolean("speaker_toggle_reviewed_0_10_52",true).apply();
        }
        buildUi();
        updates=new BroadcastReceiver(){ public void onReceive(Context c,Intent i){
            String t=i.getStringExtra("type"), x=i.getStringExtra("text");
            if("PARTIAL".equals(t) && captureRunning){ status.setText(x==null||x.isEmpty()?"Pausar — väntar på tal":x); }
            else if("FINAL".equals(t)){ if(x!=null&&!x.isEmpty()) live.setText(x); if(captureRunning) status.setText("Aktiv • sparad lokalt"); }
            else if("STATUS".equals(t) && (x!=null&&(x.startsWith("Fil klar")||x.startsWith("Filfel")))){
                setCaptureUi(false);sessionHint.setText("Ingen aktiv session • ljud sparas inte");status.setText(x);refreshHistory();
            }
            else if(x!=null && captureRunning) status.setText(x);
        }};
        registerReceiver(updates,new IntentFilter("se.svahnen.transcribe.UPDATE"),Context.RECEIVER_NOT_EXPORTED);
        if(getIntent().getBooleanExtra("diagnostic_tts",false)) speakDiagnostic();
    }

    @Override protected void onNewIntent(Intent intent){super.onNewIntent(intent);setIntent(intent);if(intent.getBooleanExtra("diagnostic_tts",false))speakDiagnostic();}

    private int dp(int v){return Math.round(v*getResources().getDisplayMetrics().density);}
    private TextView text(String s,float size,int color){TextView v=new TextView(this);v.setText(s);v.setTextSize(size);v.setTextColor(color);return v;}
    private TextView label(String s,float size,int color){TextView v=text(s,size,color);v.setPadding(dp(4),dp(5),dp(4),dp(5));return v;}
    private GradientDrawable shape(int color,float radius){GradientDrawable g=new GradientDrawable();g.setColor(color);g.setCornerRadius(dp((int)radius));return g;}
    private LinearLayout card(){LinearLayout c=new LinearLayout(this);c.setOrientation(LinearLayout.VERTICAL);c.setPadding(dp(16),dp(14),dp(16),dp(14));c.setBackground(shape(panel,18));return c;}
    private LinearLayout.LayoutParams full(int h){return new LinearLayout.LayoutParams(-1,h);}

    private void buildUi(){
        LinearLayout root=new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setPadding(dp(16),dp(12),dp(16),dp(8)); root.setBackgroundColor(bg);
        LinearLayout toolbar=new LinearLayout(this); toolbar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles=new LinearLayout(this); titles.setOrientation(LinearLayout.VERTICAL); titles.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        TextView brand=text("TRANSCRIBE",22,white); brand.setTypeface(Typeface.DEFAULT,Typeface.BOLD); titles.addView(brand);
        titles.addView(text("offline • svenska + English",12,muted)); toolbar.addView(titles);
        TextView menu=text("⋮",30,white); menu.setGravity(Gravity.CENTER); menu.setPadding(dp(12),0,dp(4),0); toolbar.addView(menu,new LinearLayout.LayoutParams(dp(42),dp(48))); root.addView(toolbar);
        menu.setOnClickListener(v->showMenu(menu));

        pageTitle=label("Live",18,white); pageTitle.setTypeface(Typeface.DEFAULT,Typeface.BOLD); root.addView(pageTitle);
        pageHost=new LinearLayout(this); pageHost.setOrientation(LinearLayout.VERTICAL); root.addView(pageHost,new LinearLayout.LayoutParams(-1,0,1));
        livePage=buildLivePage(); historyPage=buildHistoryPage(); settingsPage=buildSettingsPage();
        pageHost.addView(livePage,new LinearLayout.LayoutParams(-1,-1)); pageHost.addView(historyPage,new LinearLayout.LayoutParams(-1,-1)); pageHost.addView(settingsPage,new LinearLayout.LayoutParams(-1,-1));
        showPage(0);
        boolean wasRunning=isCaptureServiceRunning();
        if(!wasRunning) getSharedPreferences("settings",MODE_PRIVATE).edit().putBoolean("capture_running",false).apply();
        setCaptureUi(wasRunning);
        if(wasRunning){status.setText("Session pågår • återansluten");sessionHint.setText("Session pågår • skärmen kan släckas • ljud sparas inte");}

        LinearLayout nav=new LinearLayout(this); nav.setPadding(0,dp(8),0,0); nav.setGravity(Gravity.CENTER); nav.setBackgroundColor(bg);
        TextView liveTab=navItem("●\nLIVE"), historyTab=navItem("▤\nHISTORIK"), settingsTab=navItem("⚙\nINSTÄLLNINGAR");
        nav.addView(liveTab,new LinearLayout.LayoutParams(0,dp(54),1)); nav.addView(historyTab,new LinearLayout.LayoutParams(0,dp(54),1)); nav.addView(settingsTab,new LinearLayout.LayoutParams(0,dp(54),1)); root.addView(nav);
        liveTab.setOnClickListener(v->showPage(0)); historyTab.setOnClickListener(v->showPage(1)); settingsTab.setOnClickListener(v->showPage(2));
        setContentView(root); refreshHistory();
    }

    private TextView navItem(String s){TextView v=text(s,11,muted);v.setGravity(Gravity.CENTER);return v;}

    private View buildLivePage(){
        LinearLayout box=new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(0,dp(8),0,0);
        LinearLayout state=card(); state.setPadding(dp(16),dp(12),dp(16),dp(12));
        LinearLayout line=new LinearLayout(this); line.setGravity(Gravity.CENTER_VERTICAL);
        TextView dot=text("●",18,accent); dot.setPadding(0,0,dp(8),0); line.addView(dot);
        status=label("Redo — tryck STARTA",14,white); line.addView(status,new LinearLayout.LayoutParams(0,-2,1));
        TextView offline=label("OFFLINE",11,accent); offline.setGravity(Gravity.CENTER); offline.setBackground(shape(Color.rgb(28,67,59),20)); line.addView(offline,new LinearLayout.LayoutParams(dp(70),dp(28)));
        state.addView(line); sessionHint=label("Ingen aktiv session • ljud sparas inte",12,muted); state.addView(sessionHint); box.addView(state,full(dp(82)));

        TextView liveHead=label("LIVE-TRANSKRIBERING",11,muted); liveHead.setPadding(dp(4),dp(18),dp(4),dp(8)); box.addView(liveHead);
        live=label("När du startar visas den senaste texten här…",20,white); live.setGravity(Gravity.TOP|Gravity.START); live.setPadding(dp(18),dp(18),dp(18),dp(18)); live.setBackground(shape(panel2,18));
        ScrollView liveScroll=new ScrollView(this); liveScroll.setFillViewport(true); liveScroll.addView(live); box.addView(liveScroll,new LinearLayout.LayoutParams(-1,0,1));

        LinearLayout buttons=new LinearLayout(this); buttons.setPadding(0,dp(12),0,dp(4));
        captureToggle=actionButton("▶  STARTA",accent);
        buttons.addView(captureToggle,new LinearLayout.LayoutParams(-1,dp(58)));
        box.addView(buttons);
        captureToggle.setOnClickListener(v->toggleCapture());
        return box;
    }

    private Button actionButton(String s,int color){Button b=new Button(this);b.setText(s);b.setTextColor(white);b.setTextSize(14);b.setAllCaps(false);b.setBackground(shape(color,16));return b;}

    private void setCaptureUi(boolean running){
        captureRunning=running;
        if(captureToggle==null) return;
        captureToggle.setText(running?"■  STOPPA":"▶  STARTA");
        captureToggle.setContentDescription(running?"Stoppa transkribering":"Starta transkribering");
        captureToggle.setBackground(shape(running?Color.rgb(156,67,64):accent,16));
    }

    private void toggleCapture(){
        if(captureRunning){
            setCaptureUi(false);
            stopService(new Intent(this,TranscriptionService.class));
            status.setText("Stoppad — sessionen sparad lokalt");
            sessionHint.setText("Ingen aktiv session • ljud sparas inte");
            refreshHistory();
        }else startCapture();
    }

    private View buildHistoryPage(){
        LinearLayout box=new LinearLayout(this);box.setOrientation(LinearLayout.VERTICAL);box.setPadding(0,dp(8),0,0);
        LinearLayout intro=card();intro.addView(label("Lokala sessioner",18,white));intro.addView(label("Vibe-kompatibel JSON sparas i Documents/Transcribe. Inga ljudfiler sparas.",13,muted));intro.addView(label("MVP-läge: live-transkribering i bakgrunden.",12,accent));box.addView(intro,full(dp(104)));
        historySearch=new EditText(this);historySearch.setSingleLine(true);historySearch.setTextSize(15);historySearch.setTextColor(white);historySearch.setHintTextColor(muted);historySearch.setHint("Sök i transkript, datum eller tid …");historySearch.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);historySearch.setPadding(dp(16),0,dp(52),0);historySearch.setBackground(shape(panel2,15));
        FrameLayout searchBox=new FrameLayout(this);
        searchBox.addView(historySearch,new FrameLayout.LayoutParams(-1,-1));
        TextView clearSearch=text("×",28,muted);clearSearch.setGravity(Gravity.CENTER);clearSearch.setContentDescription("Rensa sökning");clearSearch.setPadding(0,0,dp(2),dp(2));clearSearch.setVisibility(View.GONE);clearSearch.setClickable(true);
        FrameLayout.LayoutParams clearParams=new FrameLayout.LayoutParams(dp(52),-1,Gravity.END);searchBox.addView(clearSearch,clearParams);
        LinearLayout.LayoutParams sp=new LinearLayout.LayoutParams(-1,dp(50));sp.setMargins(0,dp(10),0,0);box.addView(searchBox,sp);
        historyResultCount=label("",12,muted);historyResultCount.setPadding(dp(4),dp(7),dp(4),0);box.addView(historyResultCount,full(dp(28)));
        historyList=new LinearLayout(this);historyList.setOrientation(LinearLayout.VERTICAL);historyList.setPadding(0,dp(12),0,dp(8));
        ScrollView s=new ScrollView(this);s.addView(historyList);box.addView(s,new LinearLayout.LayoutParams(-1,0,1));
        Button importAudio=actionButton("IMPORTERA LJUDFIL",panel2);box.addView(importAudio,full(dp(50)));importAudio.setOnClickListener(v->pickAudio());
        Button folder=actionButton("ÖPPNA FILMAPP",panel2);box.addView(folder,full(dp(50)));folder.setOnClickListener(v->openFolder());
        clearSearch.setOnClickListener(v->historySearch.setText(""));
        historySearch.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int start,int count,int after){}public void onTextChanged(CharSequence s,int start,int before,int count){clearSearch.setVisibility(s.length()>0?View.VISIBLE:View.GONE);refreshHistory();}public void afterTextChanged(Editable e){}});
        return box;
    }

    private View buildSettingsPage(){
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setClipToPadding(false);
        LinearLayout box=new LinearLayout(this);box.setOrientation(LinearLayout.VERTICAL);box.setPadding(0,dp(8),0,dp(16));
        scroll.addView(box,new ScrollView.LayoutParams(-1,-2));
        LinearLayout model=card();model.addView(label("Transkriberingsläge",16,white));model.addView(label("SV + EN är appens språkpolicy. Kroko använder separata språkmodeller; Omnilingual finns kvar som snabb fallback utan hård språkspärr.",12,muted));
        modelMode=new Spinner(this);
        String[] modelLabels={"Kvalitet • small q5 (filimport)","Heldag • base q8/q5 (Whisper)","Snabb • tiny q5/q8 (lägre precision)","Fallback • Omnilingual 300M (offline)","Snabb live • Kroko SV + EN","Reserv • Vosk (streaming)"};
        ArrayAdapter<String> modelAdapter=new ArrayAdapter<String>(this,android.R.layout.simple_spinner_item,modelLabels){
            @Override public View getView(int position,View convertView,ViewGroup parent){
                TextView v=(TextView)super.getView(position,convertView,parent);
                v.setTextColor(white);v.setTextSize(14);v.setPadding(dp(8),dp(8),dp(8),dp(8));
                return v;
            }
            @Override public View getDropDownView(int position,View convertView,ViewGroup parent){
                TextView v=(TextView)super.getDropDownView(position,convertView,parent);
                v.setTextColor(Color.BLACK);v.setTextSize(14);v.setBackgroundColor(Color.WHITE);v.setPadding(dp(12),dp(12),dp(12),dp(12));
                return v;
            }
        };
        modelAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        modelMode.setAdapter(modelAdapter);
        // Base-q8 is the practical all-day default on older phones. Migrate
        // the previous four-choice menu; the old small-q5 entry is disabled
        // because this handset's native bridge can return invalid UTF-8 for it.
        SharedPreferences sp=getSharedPreferences("settings",MODE_PRIVATE);
        if(!sp.getBoolean("model_choices_v2",false)){
            int old=sp.getInt("model_choice",2);
            int mapped=old==0?0:old==1?0:old==2?1:4;
            sp.edit().putInt("model_choice",mapped).putBoolean("model_choices_v2",true).apply();
        }
        int savedMode=sp.getInt("model_choice",1);
        modelMode.setSelection(Math.max(0,Math.min(5,savedMode)));
        modelMode.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){
            public void onNothingSelected(android.widget.AdapterView<?> p){}
            public void onItemSelected(android.widget.AdapterView<?> p,View v,int position,long id){
                getSharedPreferences("settings",MODE_PRIVATE).edit().putInt("model_choice",position).apply();
            }
        });
        model.addView(modelMode);box.addView(model,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout lang=card();lang.addView(label("Språk",16,white));lang.addView(label("Endast svenska och English. Vid språkbyte gör Whisper ett nytt prov.",13,muted));TextView chosen=label("SV + EN  •  POLICY",14,Color.rgb(93,190,164));chosen.setPadding(dp(4),dp(12),dp(4),0);lang.addView(chosen);box.addView(lang,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout speakers=card();
        speakers.addView(label("Talaridentifiering",16,white));
        Switch speakerToggle=new Switch(this);
        speakerToggle.setText("Experimentell Person 1–10");
        speakerToggle.setTextColor(white);speakerToggle.setTextSize(14);
        speakerToggle.setContentDescription("Aktivera experimentell talaridentifiering");
        speakerToggle.setChecked(sp.getBoolean("speaker_diarization",false));
        speakerToggle.setOnCheckedChangeListener((button,checked)->getSharedPreferences("settings",MODE_PRIVATE).edit().putBoolean("speaker_diarization",checked).apply());
        speakers.addView(speakerToggle);
        speakers.addView(label("Tilldelar anonyma etiketter per talarblock och sparar dem i JSON. Den lokala modellen känner inte igen namn, kan blanda ihop liknande röster och hanterar inte överlappande tal perfekt. Avstängd som standard.",13,muted));
        TextView headroom=label("Experimentell funktion • max 10 röster • ingen ljudfil sparas.",12,accent);
        headroom.setPadding(dp(4),dp(8),dp(4),0);speakers.addView(headroom);box.addView(speakers,new LinearLayout.LayoutParams(-1,-2));
        Button battery=actionButton("BATTERIOPTIMERING",panel2);box.addView(battery,full(dp(52)));battery.setOnClickListener(v->batterySettings());
        Button test=actionButton("TESTA MIKROFON MED TTS",panel2);box.addView(test,full(dp(52)));test.setOnClickListener(v->speakDiagnostic());
        TextView privacy=label("PRIVAT LOKALT\nTranskriberingen körs på telefonen. Text sparas som JSON i Documents/Transcribe, läsbart över USB eller filhantering. Inga ljudfiler sparas.\n\nFör heldagsbruk: tillåt obegränsad batterianvändning för appen och undvik direkt sol eller varm bil.",13,muted);privacy.setPadding(dp(8),dp(18),dp(8),dp(8));box.addView(privacy);return scroll;
    }

    private void showPage(int page){if(livePage==null)return;livePage.setVisibility(page==0?View.VISIBLE:View.GONE);historyPage.setVisibility(page==1?View.VISIBLE:View.GONE);settingsPage.setVisibility(page==2?View.VISIBLE:View.GONE);pageTitle.setText(page==0?"Live":page==1?"Historik":"Inställningar");if(page==1)refreshHistory();}

    @SuppressWarnings("deprecation")
    private boolean isCaptureServiceRunning(){
        ActivityManager am=(ActivityManager)getSystemService(ACTIVITY_SERVICE);
        for(ActivityManager.RunningServiceInfo info:am.getRunningServices(100))
            if(TranscriptionService.class.getName().equals(info.service.getClassName())) return true;
        return false;
    }

    private void showMenu(View anchor){
        PopupMenu p=new PopupMenu(this,anchor);p.getMenu().add("Starta / fortsätt");p.getMenu().add("Visa historik");p.getMenu().add("Inställningar");p.getMenu().add("Batterioptimering");p.getMenu().add("Om Transcribe");
        p.setOnMenuItemClickListener(item->{String s=item.getTitle().toString();if(s.startsWith("Starta")){showPage(0);startCapture();}else if(s.startsWith("Visa"))showPage(1);else if(s.startsWith("Inställ"))showPage(2);else if(s.startsWith("Batteri"))batterySettings();else new AlertDialog.Builder(this).setTitle("Transcribe").setMessage("Offline svensk + engelsk transkribering\n\nJSON sparas lokalt. Inga ljudfiler skickas någonstans.").setPositiveButton("OK",null).show();return true;});p.show();
    }

    private void startCapture(){
        if(ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){ActivityCompat.requestPermissions(this,new String[]{Manifest.permission.RECORD_AUDIO},42);return;}
        Intent i=new Intent(this,TranscriptionService.class);i.putExtra("locale","auto");int choice=modelMode.getSelectedItemPosition();getSharedPreferences("settings",MODE_PRIVATE).edit().remove("file_uri").putInt("model_choice",choice).putBoolean("capture_running",true).apply();i.putExtra("model_mode",choice==0?"quality":modelModeForChoice(choice));ContextCompat.startForegroundService(this,i);setCaptureUi(true);status.setText(choice==0?"Startar Whisper base q5/q8…":choice==1?"Startar Whisper base q5/q8…":choice==2?"Startar snabb Whisper tiny…":choice==3?"Startar Omnilingual live…":choice==4?"Startar Kroko SV + EN…":"Startar Vosk streaming…");sessionHint.setText("Session pågår • skärmen kan släckas • ljud sparas inte");showPage(0);
    }

    private void pickAudio(){
        Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT);i.setType("audio/*");i.addCategory(Intent.CATEGORY_OPENABLE);
        try{startActivityForResult(i,PICK_AUDIO);}catch(Exception e){status.setText("Filväljaren kunde inte starta");}
    }

    @Override protected void onActivityResult(int requestCode,int resultCode,Intent data){
        super.onActivityResult(requestCode,resultCode,data);
        if(requestCode!=PICK_AUDIO||resultCode!=RESULT_OK||data==null||data.getData()==null)return;
        Uri uri=data.getData();
        try{getContentResolver().takePersistableUriPermission(uri,data.getFlags()&(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION));}catch(Exception ignored){}
        if(captureRunning) stopService(new Intent(this,TranscriptionService.class));
        Intent i=new Intent(this,TranscriptionService.class);i.putExtra("file_uri",uri.toString());
        int choice=modelMode.getSelectedItemPosition();i.putExtra("model_mode",modelModeForChoice(choice));
        getSharedPreferences("settings",MODE_PRIVATE).edit().putBoolean("capture_running",true).apply();
        ContextCompat.startForegroundService(this,i);setCaptureUi(true);showPage(0);status.setText("Importerar ljudfil…");sessionHint.setText("Fil bearbetas lokalt • ingen ljudkopia sparas");
    }

    private String modelModeForChoice(int choice){return choice==0?"quality_full":choice==1?"quality":choice==2?"realtime":choice==3?"sherpa":choice==4?"kroko":"vosk";}

    private void batterySettings(){
        // Try the package-specific request first so the user lands on the
        // correct app. OxygenOS 12 may reject it; the general list is stable.
        try{
            PowerManager pm=(PowerManager)getSystemService(POWER_SERVICE);
            if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.M&&!pm.isIgnoringBatteryOptimizations(getPackageName())){
                Intent request=new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                request.setData(Uri.parse("package:"+getPackageName()));
                startActivity(request); return;
            }
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
        catch(Exception e){try{startActivity(new Intent(Settings.ACTION_SETTINGS));}catch(Exception ignored){}}
    }
    private void openFolder(){try{startActivity(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE));}catch(Exception ignored){}}
    private void speakDiagnostic(){
        status.setText("Spelar kontrollerad testfras…");
        if(tts!=null){tts.speak("",TextToSpeech.QUEUE_FLUSH,null,"clear");}
        tts=new TextToSpeech(this,result->{
            if(result==TextToSpeech.SUCCESS){
                tts.setLanguage(Locale.US);tts.setSpeechRate(0.85f);
                tts.speak("This is a controlled transcription test. The phone should recognize every sentence clearly and preserve the meaning. We are testing English speech for long offline meetings.",TextToSpeech.QUEUE_FLUSH,null,"diagnostic");
            }else status.setText("TTS-test kunde inte starta");
        });
    }

    private void refreshHistory(){
        if(historyList==null)return;
        final int generation=++historyRefreshGeneration;
        historyExecutor.execute(()->{
            File d=getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS);
            File[] all=d==null?null:d.listFiles((x,n)->n.endsWith(".json")||n.endsWith(".srt"));
            if(all!=null){
                HashSet<String> seen=new HashSet<>();
                for(File candidate:all){
                    String base=baseName(candidate);
                    if(!seen.add(base))continue;
                    File json=new File(candidate.getParentFile(),base+".json");
                    readCachedHistoryMeta(json.isFile()?json:candidate);
                }
            }
            historyHandler.post(()->{
                if(generation==historyRefreshGeneration)renderHistory();
            });
        });
    }

    private void renderHistory(){
        if(historyList==null)return;
        historyList.removeAllViews();
        File d=getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS);
        File[] all=d==null?null:d.listFiles((x,n)->n.endsWith(".json")||n.endsWith(".srt"));
        if(all==null||all.length==0){
            if(historyResultCount!=null)historyResultCount.setText("0 sessioner");
            TextView empty=label("Inga sessioner ännu\n\nStarta en session så visas JSON-filerna här.",14,muted);
            empty.setPadding(dp(16),dp(20),dp(16),dp(20)); empty.setBackground(shape(panel,18)); historyList.addView(empty);
            return;
        }
        Arrays.sort(all,(a,b)->Long.compare(b.lastModified(),a.lastModified()));
        ArrayList<File> fs=new ArrayList<>();
        HashSet<String> sessionBases=new HashSet<>();
        for(File candidate:all){
            String base=baseName(candidate);
            if(!sessionBases.add(base))continue;
            File json=new File(candidate.getParentFile(),base+".json");
            fs.add(json.isFile()?json:candidate);
        }
        String query=historySearch==null?"":historySearch.getText().toString().trim();
        // A process killed by Android/OxygenOS may leave its last JSON with
        // status=active because the service never reached its finally block.
        // The badge must represent the one session that is live now, not every
        // historical file that was once active. The list is newest-first.
        File liveSession=null;
        boolean liveService=isCaptureServiceRunning()
            && !getSharedPreferences("settings",MODE_PRIVATE).contains("file_uri");
        if(liveService){
            for(File candidate:fs){
                if(!candidate.getName().endsWith(".json"))continue;
                HistoryMeta candidateMeta=readCachedHistoryMeta(candidate);
                if(candidateMeta.live){liveSession=candidate;break;}
            }
        }
        int matching=0;
        int shown=0;
        for(File f:fs){
            HistoryMeta h=readCachedHistoryMeta(f);
            h.live=h.live&&liveSession!=null&&f.equals(liveSession);
            if(!matchesHistory(h,f,query))continue;
            matching++;
            if(shown>=MAX_HISTORY_SESSIONS)continue;
            shown++;
            LinearLayout row=new LinearLayout(this);row.setOrientation(LinearLayout.VERTICAL);row.setPadding(dp(16),dp(14),dp(16),dp(14));row.setBackground(shape(panel,16));
            LinearLayout heading=new LinearLayout(this);heading.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout headingText=new LinearLayout(this);headingText.setOrientation(LinearLayout.VERTICAL);headingText.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
            TextView date=label(h.dateLabel,17,white);date.setTypeface(Typeface.DEFAULT,Typeface.BOLD);date.setPadding(0,0,0,dp(3));headingText.addView(date);
            TextView session=label("Session • "+h.timeLabel,12,muted);session.setPadding(0,0,0,0);headingText.addView(session);heading.addView(headingText);
            if(h.live){
                TextView liveBadge=label("LIVE",11,Color.rgb(255,150,150));liveBadge.setGravity(Gravity.CENTER);liveBadge.setTypeface(Typeface.DEFAULT,Typeface.BOLD);liveBadge.setPadding(dp(8),0,dp(8),0);liveBadge.setBackground(shape(Color.rgb(92,35,42),20));
                heading.addView(liveBadge,new LinearLayout.LayoutParams(-2,dp(30)));
            }
            TextView badge=label(h.qualityLabel,11,h.qualityGood?accent:Color.rgb(245,184,91));badge.setGravity(Gravity.CENTER);badge.setPadding(dp(8),0,dp(8),0);badge.setBackground(shape(h.qualityGood?Color.rgb(28,67,59):Color.rgb(76,59,29),20));heading.addView(badge,new LinearLayout.LayoutParams(-2,dp(30)));row.addView(heading);
            TextView details=label(h.durationLabel+"  •  "+h.wordCount+" ord  •  "+Math.max(1,f.length()/1024)+" KB",12,muted);details.setPadding(dp(2),dp(9),0,dp(2));row.addView(details);
            TextView preview=label(h.preview.isEmpty()?"(ingen text ännu)":"\""+h.preview+"\"",13,white);preview.setMaxLines(2);preview.setEllipsize(android.text.TextUtils.TruncateAt.END);preview.setPadding(dp(2),dp(3),0,dp(2));row.addView(preview);
            LinearLayout actions=new LinearLayout(this);actions.setGravity(Gravity.CENTER_VERTICAL);actions.setPadding(0,dp(7),0,0);
            TextView hint=label("JSON  •  tryck för att öppna",11,muted);hint.setPadding(dp(2),0,0,0);actions.addView(hint,new LinearLayout.LayoutParams(0,-2,1));
            Button delete=actionButton("RADERA",Color.rgb(76,45,48));delete.setTextSize(11);delete.setContentDescription("Radera "+h.dateLabel);actions.addView(delete,new LinearLayout.LayoutParams(dp(86),dp(38)));row.addView(actions);
            LinearLayout.LayoutParams rp=new LinearLayout.LayoutParams(-1,-2);rp.setMargins(0,0,0,dp(9));historyList.addView(row,rp);
            row.setOnClickListener(v->showTranscript(f,query));
            delete.setOnClickListener(v->confirmDelete(f,h));
        }
        if(historyResultCount!=null){
            String capNote=matching>shown?" • visar de senaste "+MAX_HISTORY_SESSIONS:"";
            historyResultCount.setText(shown+" av "+matching+" matchande sessioner"+capNote+(query.isEmpty()?"":" • fuzzy-sökning aktiv"));
        }
        if(shown==0){TextView empty=label("Inget matchade sökningen.\n\nProva ett namn, ett ord eller datum som 20260919.",14,muted);empty.setPadding(dp(16),dp(20),dp(16),dp(20));empty.setBackground(shape(panel,18));historyList.addView(empty);}
    }

    private boolean matchesHistory(HistoryMeta h,File file,String query){
        if(query==null||query.trim().isEmpty())return true;
        String hay=normalizeSearch(h.dateLabel+" "+h.timeLabel+" "+h.preview+" "+file.getName());
        for(String token:normalizeSearch(query).split("\\s+")){
            if(token.isEmpty())continue;
            if(hay.contains(token))continue;
            boolean close=false;
            for(String word:hay.split("[^\\p{L}\\p{N}]+")){
                if(!word.isEmpty()&&levenshtein(token,word)<=Math.max(1,Math.min(2,token.length()/4))){close=true;break;}
            }
            if(!close)return false;
        }
        return true;
    }

    private String normalizeSearch(String value){
        if(value==null)return "";
        String n=java.text.Normalizer.normalize(value.toLowerCase(new Locale("sv","SE")),java.text.Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+","");
    }

    private int levenshtein(String a,String b){
        int[] prev=new int[b.length()+1],cur=new int[b.length()+1];
        for(int j=0;j<=b.length();j++)prev[j]=j;
        for(int i=1;i<=a.length();i++){
            cur[0]=i;
            for(int j=1;j<=b.length();j++)cur[j]=Math.min(Math.min(cur[j-1]+1,prev[j]+1),prev[j-1]+(a.charAt(i-1)==b.charAt(j-1)?0:1));
            int[] swap=prev;prev=cur;cur=swap;
        }
        return prev[b.length()];
    }

    private void confirmDelete(File session,HistoryMeta h){
        new AlertDialog.Builder(this).setTitle("Radera session?").setMessage(h.dateLabel+" • "+h.timeLabel+"\n\nJSON och eventuell äldre SRT tas bort från telefonen. Det går inte att ångra.").setNegativeButton("AVBRYT",null).setPositiveButton("RADERA",(d,w)->deleteSession(session)).show();
    }

    private void deleteSession(File session){
        if(session==null||!session.isFile())return;
        String base=baseName(session);
        File json=new File(session.getParentFile(),base+".json");
        File srt=new File(session.getParentFile(),base+".srt");
        boolean jsonDeleted=!json.exists()||json.delete();
        boolean srtDeleted=!srt.exists()||srt.delete();
        deletePublicFile(base+".json");deletePublicFile(base+".srt");
        if(jsonDeleted&&srtDeleted)Toast.makeText(this,"Session raderad",Toast.LENGTH_SHORT).show();
        else Toast.makeText(this,"Kunde inte radera alla sessionsfiler",Toast.LENGTH_SHORT).show();
        refreshHistory();
    }

    private String baseName(File file){
        String name=file==null?"":file.getName();
        int dot=name.lastIndexOf('.');
        return dot>0?name.substring(0,dot):name;
    }

    private void deletePublicFile(String displayName){
        if(Build.VERSION.SDK_INT<29||displayName==null)return;
        Uri files=MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        try(Cursor c=getContentResolver().query(files,new String[]{MediaStore.Files.FileColumns._ID},MediaStore.Files.FileColumns.DISPLAY_NAME+"=? AND "+MediaStore.Files.FileColumns.RELATIVE_PATH+"=?",new String[]{displayName,Environment.DIRECTORY_DOCUMENTS+"/Transcribe/"},null)){
            if(c==null)return;
            while(c.moveToNext()){
                long id=c.getLong(0);getContentResolver().delete(ContentUris.withAppendedId(files,id),null,null);
            }
        }catch(Exception ignored){}
    }

    private static class HistoryMeta{
        String dateLabel="Okänt datum",timeLabel="lokal session",durationLabel="okänd längd",preview="";
        int wordCount=0; boolean qualityGood=true,live; String qualityLabel="✓ stabil";
    }

    private static class HistoryCacheEntry{
        long modified,length;
        HistoryMeta meta;
        HistoryCacheEntry(long m,long l,HistoryMeta h){modified=m;length=l;meta=h;}
    }

    private HistoryMeta copyHistoryMeta(HistoryMeta source){
        HistoryMeta h=new HistoryMeta();
        h.dateLabel=source.dateLabel; h.timeLabel=source.timeLabel;
        h.durationLabel=source.durationLabel; h.preview=source.preview;
        h.wordCount=source.wordCount; h.qualityGood=source.qualityGood;
        h.live=source.live; h.qualityLabel=source.qualityLabel;
        return h;
    }

    private HistoryMeta readCachedHistoryMeta(File session){
        if(session==null)return new HistoryMeta();
        String key=session.getAbsolutePath();
        long modified=session.lastModified(), length=session.length();
        HistoryCacheEntry cached=historyMetaCache.get(key);
        if(cached!=null&&cached.modified==modified&&cached.length==length)
            return copyHistoryMeta(cached.meta);
        HistoryMeta parsed=readHistoryMeta(session);
        historyMetaCache.put(key,new HistoryCacheEntry(modified,length,parsed));
        return copyHistoryMeta(parsed);
    }
    private HistoryMeta readHistoryMeta(File session){
        HistoryMeta h=new HistoryMeta();
        String body=readUtf8(session);
        String meta=session.getName().endsWith(".json")?body:readUtf8(new File(session.getParentFile(),baseName(session)+".json"));
        if(session.getName().endsWith(".json")){
            try{
                JSONObject root=new JSONObject(body);
                h.live="active".equals(root.optString("status"));
                JSONObject quality=root.optJSONObject("quality");
                JSONArray segments=root.optJSONArray("segments");
                long lastCs=0;StringBuilder preview=new StringBuilder();
                if(segments!=null)for(int i=0;i<segments.length();i++){
                    JSONObject segment=segments.optJSONObject(i);if(segment==null)continue;
                    lastCs=Math.max(lastCs,segment.optLong("stop",0));
                    String text=segment.optString("text","").trim();
                    if(segment.has("speaker"))text="Person "+(segment.optInt("speaker",0)+1)+": "+text;
                    h.wordCount+=countWords(text);
                    if(preview.length()<180&&!text.isEmpty()){if(preview.length()>0)preview.append(' ');preview.append(text);}
                }
                if(lastCs>0)h.durationLabel=formatDuration(lastCs*10);
                h.preview=preview.toString().replaceAll("\\s+"," ").trim();
                if(h.preview.length()>180)h.preview=h.preview.substring(0,180).trim()+"…";
                if(quality!=null){
                    int dropped=quality.optInt("queue_dropped_chunks",0),thermal=quality.optInt("thermal_pause_events",0);
                    if(dropped>0){h.qualityGood=false;h.qualityLabel="⚠ "+dropped+" tappade";}
                    else if(thermal>0){h.qualityGood=false;h.qualityLabel="⚠ värmepaus";}
                    else h.qualityLabel="✓ inga tappade";
                }
            }catch(Exception ignored){}
        }else{
            java.util.regex.Matcher stamp=java.util.regex.Pattern.compile("(?m)^(\\d{2}:\\d{2}:\\d{2},\\d{3})\\s+-->\\s+(\\d{2}:\\d{2}:\\d{2},\\d{3})\\s*$").matcher(body);
            long last=-1;
            while(stamp.find())last=parseSrtTime(stamp.group(2));
            if(last>=0)h.durationLabel=formatDuration(last);
            String[] blocks=body.split("\\r?\\n\\s*\\r?\\n");
            StringBuilder preview=new StringBuilder();
            for(String block:blocks){
                String[] lines=block.trim().split("\\r?\\n");
                if(lines.length<2)continue;
                int textStart=lines[0].matches("\\d+")?2:1;
                for(int i=textStart;i<lines.length;i++){
                    String line=lines[i].trim();
                    if(line.isEmpty()||line.matches("\\d{2}:\\d{2}:\\d{2},\\d{3}.*"))continue;
                    h.wordCount+=countWords(line);
                    if(preview.length()<180){if(preview.length()>0)preview.append(' ');preview.append(line);}
                }
            }
            h.preview=preview.toString().replaceAll("\\s+"," ").trim();
            if(h.preview.length()>180)h.preview=h.preview.substring(0,180).trim()+"…";
        }
        java.util.regex.Matcher fileStamp=java.util.regex.Pattern.compile("session-(\\d{8}-\\d{6})").matcher(session.getName());
        if(fileStamp.find()){
            try{
                Date d=new java.text.SimpleDateFormat("yyyyMMdd-HHmmss",Locale.US).parse(fileStamp.group(1));
                h.dateLabel=new java.text.SimpleDateFormat("d MMMM yyyy",new Locale("sv","SE")).format(d);
                h.timeLabel=new java.text.SimpleDateFormat("HH:mm",Locale.US).format(d);
            }catch(Exception ignored){}
        }
        int dropped=number(meta,"queue_dropped_chunks");
        int thermal=number(meta,"thermal_pause_events");
        if(!session.getName().endsWith(".json")){
            h.live=meta.contains("\"status\": \"active\"")||meta.contains("\"status\":\"active\"");
            if(dropped>0){h.qualityGood=false;h.qualityLabel="⚠ "+dropped+" tappade";}
            else if(thermal>0){h.qualityGood=false;h.qualityLabel="⚠ värmepaus";}
            else if(!meta.isEmpty())h.qualityLabel="✓ inga tappade";
        }
        return h;
    }

    private String readUtf8(File f){
        if(f==null||!f.isFile())return "";
        try{return new String(java.nio.file.Files.readAllBytes(f.toPath()),"UTF-8");}catch(Exception e){return "";}
    }
    private int number(String body,String key){
        if(body==null||body.isEmpty())return 0;
        java.util.regex.Matcher m=java.util.regex.Pattern.compile("\\\""+key+"\\\"\\s*:\\s*(-?\\d+)").matcher(body);
        return m.find()?Integer.parseInt(m.group(1)):0;
    }
    private int countWords(String s){
        java.util.regex.Matcher m=java.util.regex.Pattern.compile("[\\p{L}\\p{N}]+(?:['’-][\\p{L}\\p{N}]+)*").matcher(s);int n=0;while(m.find())n++;return n;
    }
    private long parseSrtTime(String s){
        try{String[] a=s.split("[:,]");return (((Long.parseLong(a[0])*60+Long.parseLong(a[1]))*60+Long.parseLong(a[2]))*1000)+Long.parseLong(a[3]);}catch(Exception e){return -1;}
    }
    private String formatDuration(long ms){long sec=Math.max(0,ms/1000);long min=sec/60;sec%=60;return min>0?min+" min "+sec+" sek":sec+" sek";}

    private void showTranscript(File srtFile,String searchQuery){
        try{
            String body=readUtf8(srtFile);
            HistoryMeta h=readHistoryMeta(srtFile);
            List<TranscriptCue> cues=srtFile.getName().endsWith(".json")?parseJsonCues(body):parseCues(body);
            int targetCue=findRelevantCueIndex(cues,searchQuery);
            int firstVisibleCue=0;
            if(cues.size()>MAX_VISIBLE_CUES){
                firstVisibleCue=targetCue>=0
                    ?Math.max(0,Math.min(targetCue-MAX_VISIBLE_CUES/3,cues.size()-MAX_VISIBLE_CUES))
                    :cues.size()-MAX_VISIBLE_CUES;
            }
            int visibleEnd=Math.min(cues.size(),firstVisibleCue+MAX_VISIBLE_CUES);
            List<TranscriptCue> visibleCues=cues.subList(firstVisibleCue,visibleEnd);
            int visibleTarget=targetCue>=firstVisibleCue&&targetCue<visibleEnd?targetCue-firstVisibleCue:-1;
            Dialog dialog=new Dialog(this);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

            LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setPadding(dp(16),dp(12),dp(16),dp(10));root.setBackgroundColor(bg);
            LinearLayout top=new LinearLayout(this);top.setGravity(Gravity.CENTER_VERTICAL);
            TextView close=text("‹",38,white);close.setGravity(Gravity.CENTER);close.setContentDescription("Stäng transkript");top.addView(close,new LinearLayout.LayoutParams(dp(48),dp(52)));
            LinearLayout heading=new LinearLayout(this);heading.setOrientation(LinearLayout.VERTICAL);heading.setPadding(dp(4),0,dp(8),0);heading.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
            TextView headingTitle=label(h.dateLabel+" • "+h.timeLabel,19,white);headingTitle.setTypeface(Typeface.DEFAULT,Typeface.BOLD);headingTitle.setPadding(0,0,0,dp(3));heading.addView(headingTitle);
            heading.addView(label(h.durationLabel+"  •  "+h.wordCount+" ord",12,muted));
            top.addView(heading);
            Button copy=actionButton("KOPIERA",panel2);copy.setTextSize(11);copy.setContentDescription("Kopiera transkript");top.addView(copy,new LinearLayout.LayoutParams(dp(96),dp(42)));
            root.addView(top,new LinearLayout.LayoutParams(-1,dp(58)));
            String subText="JSON  •  lokalt sparad  •  tryck tillbaka för historiken";
            if(cues.size()>MAX_VISIBLE_CUES)subText="JSON  •  lång session: visar "+(firstVisibleCue+1)+"–"+visibleEnd+" av "+cues.size()+" segment • sök för att hoppa";
            TextView sub=label(subText,12,muted);sub.setPadding(dp(52),0,0,dp(12));root.addView(sub);

            LinearLayout cueList=new LinearLayout(this);cueList.setOrientation(LinearLayout.VERTICAL);cueList.setPadding(0,dp(2),0,dp(78));
            if(cues.isEmpty()){
                TextView empty=label("(ingen text ännu)",17,muted);empty.setPadding(dp(16),dp(22),dp(16),dp(22));empty.setBackground(shape(panel,16));cueList.addView(empty);
            }else for(int cueIndex=0;cueIndex<visibleCues.size();cueIndex++){
                TranscriptCue cue=visibleCues.get(cueIndex);
                LinearLayout card=card();card.setPadding(dp(14),dp(11),dp(14),dp(12));
                if(cueIndex==visibleTarget)card.setBackground(shape(Color.rgb(39,66,59),16));
                TextView time=label(cue.start+"  →  "+cue.end,12,accent);time.setTypeface(Typeface.DEFAULT,Typeface.BOLD);time.setPadding(0,0,0,dp(6));card.addView(time);
                TextView transcript=label(cue.text,17,white);transcript.setTextIsSelectable(true);transcript.setLineSpacing(0,1.05f);transcript.setPadding(0,0,0,0);card.addView(transcript);
                LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,-2);cp.setMargins(0,0,0,dp(10));cueList.addView(card,cp);
            }
            FrameLayout transcriptViewport=new FrameLayout(this);
            ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setClipToPadding(false);scroll.addView(cueList,new ScrollView.LayoutParams(-1,-2));
            transcriptViewport.addView(scroll,new FrameLayout.LayoutParams(-1,-1));
            TextView jumpEnd=text("↓",25,white);jumpEnd.setGravity(Gravity.CENTER);jumpEnd.setContentDescription("Hoppa till slutet");jumpEnd.setBackground(shape(Color.rgb(47,91,83),28));
            FrameLayout.LayoutParams jumpParams=new FrameLayout.LayoutParams(dp(54),dp(54),Gravity.BOTTOM|Gravity.END);jumpParams.setMargins(0,0,dp(12),dp(12));transcriptViewport.addView(jumpEnd,jumpParams);
            jumpEnd.setOnClickListener(v->scroll.post(()->scroll.smoothScrollTo(0,Math.max(0,cueList.getBottom()))));
            root.addView(transcriptViewport,new LinearLayout.LayoutParams(-1,0,1));
            close.setOnClickListener(v->dialog.dismiss());
            copy.setOnClickListener(v->copyTranscript(cues));
            dialog.setContentView(root);dialog.show();
            if(visibleTarget>=0)scroll.post(()->{if(visibleTarget<cueList.getChildCount())scroll.smoothScrollTo(0,Math.max(0,cueList.getChildAt(visibleTarget).getTop()-dp(18)));});
            Window w=dialog.getWindow();
            if(w!=null){w.setBackgroundDrawable(new ColorDrawable(bg));w.setLayout(-1,-1);w.setStatusBarColor(bg);w.setNavigationBarColor(bg);}
        }catch(Exception e){new AlertDialog.Builder(this).setTitle("Kunde inte läsa sessionen").setMessage(e.getMessage()).setPositiveButton("OK",null).show();}
    }

    private int findRelevantCueIndex(List<TranscriptCue> cues,String query){
        String normalized=normalizeSearch(query);
        if(normalized.isEmpty())return -1;
        String[] tokens=normalized.split("\\s+");
        for(int i=0;i<cues.size();i++){
            String hay=normalizeSearch(cues.get(i).text);
            for(String token:tokens)if(!token.isEmpty()&&hay.contains(token))return i;
        }
        // Keep the same small fuzzy tolerance as the history filter for names
        // or words that Whisper rendered slightly differently.
        for(int i=0;i<cues.size();i++){
            String[] words=normalizeSearch(cues.get(i).text).split("[^\\p{L}\\p{N}]+");
            for(String token:tokens)for(String word:words)
                if(!token.isEmpty()&&!word.isEmpty()&&levenshtein(token,word)<=Math.max(1,Math.min(2,token.length()/4)))return i;
        }
        return -1;
    }

    private static class TranscriptCue{String start,end,text;TranscriptCue(String a,String b,String c){start=a;end=b;text=c;}}

    private List<TranscriptCue> parseJsonCues(String body){
        List<TranscriptCue> out=new ArrayList<>();
        if(body==null||body.trim().isEmpty())return out;
        try{
            JSONArray segments=new JSONObject(body).optJSONArray("segments");
            if(segments==null)return out;
            for(int i=0;i<segments.length();i++){
                JSONObject segment=segments.optJSONObject(i);if(segment==null)continue;
                String text=segment.optString("text","").trim();if(text.isEmpty())continue;
                if(segment.has("speaker"))text="Person "+(segment.optInt("speaker",0)+1)+": "+text;
                out.add(new TranscriptCue(clock(segment.optLong("start",0)),clock(segment.optLong("stop",0)),text));
            }
        }catch(Exception ignored){}
        return out;
    }

    private List<TranscriptCue> parseCues(String body){
        List<TranscriptCue> out=new ArrayList<>();
        if(body==null||body.trim().isEmpty())return out;
        String[] blocks=body.split("\\r?\\n\\s*\\r?\\n");
        for(String block:blocks){
            String[] lines=block.trim().split("\\r?\\n");
            if(lines.length<2)continue;
            int timeLine=lines[0].matches("\\d+")?1:0;
            if(timeLine>=lines.length||!lines[timeLine].contains("-->"))continue;
            String[] times=lines[timeLine].split("\\s+-->\\s+");
            if(times.length<2)continue;
            StringBuilder text=new StringBuilder();
            for(int i=timeLine+1;i<lines.length;i++){String line=lines[i].trim();if(!line.isEmpty()){if(text.length()>0)text.append(' ');text.append(line);}}
            if(text.length()>0)out.add(new TranscriptCue(clock(times[0]),clock(times[1]),text.toString()));
        }
        return out;
    }

    private String clock(String value){
        if(value==null)return "--:--";
        String s=value.trim();
        return s.length()>=8?s.substring(0,8):s;
    }

    private String clock(long centiseconds){
        long totalSeconds=Math.max(0,centiseconds/100);
        return String.format(Locale.US,"%02d:%02d:%02d",totalSeconds/3600,(totalSeconds/60)%60,totalSeconds%60);
    }

    private void copyTranscript(List<TranscriptCue> cues){
        StringBuilder all=new StringBuilder();
        for(TranscriptCue cue:cues){if(all.length()>0)all.append("\\n\\n");all.append(cue.text);}
        ClipboardManager cm=(ClipboardManager)getSystemService(CLIPBOARD_SERVICE);cm.setPrimaryClip(ClipData.newPlainText("Transcribe",all.toString()));
        Toast.makeText(this,"Transkript kopierat",Toast.LENGTH_SHORT).show();
    }

    @Override protected void onDestroy(){if(updates!=null)unregisterReceiver(updates);if(tts!=null)tts.shutdown();historyExecutor.shutdownNow();super.onDestroy();}
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g);if(r==42&&g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED)startCapture();}
}
