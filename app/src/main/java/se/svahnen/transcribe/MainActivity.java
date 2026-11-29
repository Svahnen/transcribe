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
    private Spinner modelMode;
    private TextView status, live, pageTitle, sessionHint;
    private Button captureToggle;
    private boolean captureRunning;
    private View livePage, historyPage, settingsPage;
    private LinearLayout pageHost;
    private ListView historyListView;
    private TextView historyEmpty;
    private HistoryAdapter historyAdapter;
    private final ArrayList<HistoryItem> historyItems=new ArrayList<>();
    private String historyShownQuery="";
    private EditText historySearch;
    private TextView historyResultCount;
    private BroadcastReceiver updates;
    private TextToSpeech tts;
    private final Handler historyHandler=new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService historyExecutor=
        java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ConcurrentHashMap<String,HistoryCacheEntry>
        historyMetaCache=new java.util.concurrent.ConcurrentHashMap<>();
    private volatile int historyRefreshGeneration;
    private final java.util.concurrent.ExecutorService detailExecutor=java.util.concurrent.Executors.newSingleThreadExecutor();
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
        handleResumeIntent(getIntent());
    }

    /** One-tap resume from the "Inspelningen stoppades" notification (activity is visible, so a mic FGS is allowed). */
    private void handleResumeIntent(Intent in){
        if(in==null||!in.getBooleanExtra("resume_capture",false)) return;
        in.removeExtra("resume_capture");
        if(!captureRunning&&!isCaptureServiceRunning()) startCapture();
    }

    @Override protected void onNewIntent(Intent intent){super.onNewIntent(intent);setIntent(intent);if(intent.getBooleanExtra("diagnostic_tts",false))speakDiagnostic();handleResumeIntent(intent);}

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
            getSharedPreferences("settings",MODE_PRIVATE).edit().putBoolean("resume_wanted",false).apply();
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
        historyListView=new ListView(this);historyListView.setDivider(null);historyListView.setDividerHeight(0);historyListView.setSelector(new ColorDrawable(Color.TRANSPARENT));historyListView.setCacheColorHint(Color.TRANSPARENT);historyListView.setFastScrollEnabled(true);historyListView.setPadding(0,dp(12),0,dp(8));historyListView.setClipToPadding(false);
        historyAdapter=new HistoryAdapter();historyListView.setAdapter(historyAdapter);
        historyEmpty=label("",14,muted);historyEmpty.setPadding(dp(16),dp(20),dp(16),dp(20));historyEmpty.setBackground(shape(panel,18));historyEmpty.setVisibility(View.GONE);
        FrameLayout listHost=new FrameLayout(this);listHost.addView(historyListView,new FrameLayout.LayoutParams(-1,-1));FrameLayout.LayoutParams ep=new FrameLayout.LayoutParams(-1,-2);ep.setMargins(0,dp(12),0,0);listHost.addView(historyEmpty,ep);
        box.addView(listHost,new LinearLayout.LayoutParams(-1,0,1));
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
        Intent i=new Intent(this,TranscriptionService.class);i.putExtra("locale","auto");int choice=modelMode.getSelectedItemPosition();getSharedPreferences("settings",MODE_PRIVATE).edit().remove("file_uri").putInt("model_choice",choice).putBoolean("capture_running",true).putBoolean("resume_wanted",true).apply();i.putExtra("model_mode",choice==0?"quality":modelModeForChoice(choice));ContextCompat.startForegroundService(this,i);setCaptureUi(true);status.setText(choice==0?"Startar Whisper base q5/q8…":choice==1?"Startar Whisper base q5/q8…":choice==2?"Startar snabb Whisper tiny…":choice==3?"Startar Omnilingual live…":choice==4?"Startar Kroko SV + EN…":"Startar Vosk streaming…");sessionHint.setText("Session pågår • skärmen kan släckas • ljud sparas inte");showPage(0);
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

    private static class HistoryItem{
        final File file; final HistoryMeta meta; final long size,modified;
        int score,kind,hits; String query="";
        HistoryItem(File f,HistoryMeta h,long s,long m){file=f;meta=h;size=s;modified=m;}
    }

    private class HistoryAdapter extends BaseAdapter{
        private class Row{LinearLayout root,card;TextView date,session,live,badge,details,preview,hint;Button delete;}
        @Override public int getCount(){return historyItems.size();}
        @Override public Object getItem(int i){return historyItems.get(i);}
        @Override public long getItemId(int i){return i;}
        @Override public View getView(int i,View convert,ViewGroup parent){
            Row r;
            if(convert==null){
                r=new Row();
                r.root=new LinearLayout(MainActivity.this);r.root.setPadding(0,0,0,dp(9));
                r.card=new LinearLayout(MainActivity.this);r.card.setOrientation(LinearLayout.VERTICAL);r.card.setPadding(dp(16),dp(14),dp(16),dp(14));r.card.setBackground(shape(panel,16));
                r.root.addView(r.card,new LinearLayout.LayoutParams(-1,-2));
                LinearLayout heading=new LinearLayout(MainActivity.this);heading.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout headingText=new LinearLayout(MainActivity.this);headingText.setOrientation(LinearLayout.VERTICAL);headingText.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
                r.date=label("",17,white);r.date.setTypeface(Typeface.DEFAULT,Typeface.BOLD);r.date.setPadding(0,0,0,dp(3));headingText.addView(r.date);
                r.session=label("",12,muted);r.session.setPadding(0,0,0,0);headingText.addView(r.session);heading.addView(headingText);
                r.live=label("LIVE",11,Color.rgb(255,150,150));r.live.setGravity(Gravity.CENTER);r.live.setTypeface(Typeface.DEFAULT,Typeface.BOLD);r.live.setPadding(dp(8),0,dp(8),0);r.live.setBackground(shape(Color.rgb(92,35,42),20));
                heading.addView(r.live,new LinearLayout.LayoutParams(-2,dp(30)));
                r.badge=label("",11,accent);r.badge.setGravity(Gravity.CENTER);r.badge.setPadding(dp(8),0,dp(8),0);heading.addView(r.badge,new LinearLayout.LayoutParams(-2,dp(30)));
                r.card.addView(heading);
                r.details=label("",12,muted);r.details.setPadding(dp(2),dp(9),0,dp(2));r.card.addView(r.details);
                r.preview=label("",13,white);r.preview.setMaxLines(2);r.preview.setEllipsize(android.text.TextUtils.TruncateAt.END);r.preview.setPadding(dp(2),dp(3),0,dp(2));r.card.addView(r.preview);
                LinearLayout actions=new LinearLayout(MainActivity.this);actions.setGravity(Gravity.CENTER_VERTICAL);actions.setPadding(0,dp(7),0,0);
                r.hint=label("JSON  •  tryck för att öppna",11,muted);r.hint.setPadding(dp(2),0,0,0);actions.addView(r.hint,new LinearLayout.LayoutParams(0,-2,1));
                r.delete=actionButton("RADERA",Color.rgb(76,45,48));r.delete.setTextSize(11);r.delete.setFocusable(false);actions.addView(r.delete,new LinearLayout.LayoutParams(dp(86),dp(38)));r.card.addView(actions);
                r.root.setTag(r);convert=r.root;
            }else r=(Row)convert.getTag();
            HistoryItem it=historyItems.get(i);HistoryMeta h=it.meta;
            r.date.setText(h.dateLabel);r.session.setText("Session • "+h.timeLabel);
            r.live.setVisibility(h.live?View.VISIBLE:View.GONE);
            r.badge.setText(h.qualityLabel);r.badge.setTextColor(h.qualityGood?accent:Color.rgb(245,184,91));r.badge.setBackground(shape(h.qualityGood?Color.rgb(28,67,59):Color.rgb(76,59,29),20));
            r.details.setText(h.durationLabel+"  •  "+h.lines+" rader  •  "+h.wordCount+" ord  •  "+Math.max(1,it.size/1024)+" KB");
            r.preview.setText(h.preview.isEmpty()?"(ingen text ännu)":"\""+h.preview+"\"");
            r.delete.setContentDescription("Radera "+h.dateLabel);
            if(it.score>0&&!it.query.isEmpty()){r.hint.setText("matchar: "+hintFor(it)+"  •  tryck för att öppna");r.hint.setTextColor(accent);}
            else{r.hint.setText("JSON  •  tryck för att öppna");r.hint.setTextColor(muted);}
            final int openMode=it.query.isEmpty()||it.score<=0?0:(it.kind&(K_TEXT|K_FUZZY))!=0?1:(it.kind&K_DATE)!=0?3:2;
            r.card.setOnClickListener(v->showTranscript(it.file,it.query,openMode));
            r.delete.setOnClickListener(v->confirmDelete(it.file,h));
            return convert;
        }
    }

    private final Runnable historyRefreshRun=this::refreshHistoryNow;
    /** Debounced: search typing and service events can call this repeatedly. */
    private void refreshHistory(){
        if(historyListView==null)return;
        historyHandler.removeCallbacks(historyRefreshRun);
        historyHandler.postDelayed(historyRefreshRun,150);
    }

    /** Everything heavy (directory listing, meta parsing, full-text search) runs on
     * historyExecutor; the UI thread only swaps in the finished item list. */
    private void refreshHistoryNow(){
        if(historyListView==null)return;
        final int generation=++historyRefreshGeneration;
        final String query=historySearch==null?"":historySearch.getText().toString().trim();
        // A process killed by Android/OxygenOS may leave its last JSON with
        // status=active. Only the newest active JSON may carry the LIVE badge,
        // and only while the capture service really runs.
        final boolean liveService=isCaptureServiceRunning()
            && !getSharedPreferences("settings",MODE_PRIVATE).contains("file_uri");
        if(historyItems.isEmpty()&&historyResultCount!=null)historyResultCount.setText("Läser sessioner …");
        historyExecutor.execute(()->{
            loadMetaDisk();
            SessionStore.migrate(this);
            java.util.List<SessionStore.Entry> listed=SessionStore.list(this);
            ArrayList<HistoryItem> items=new ArrayList<>();
            {
                HashMap<String,SessionStore.Entry> byBase=new HashMap<>();
                entryByName.clear();
                for(SessionStore.Entry e:listed){
                    entryByName.put(e.name,e);
                    String base=baseName(new File(e.name));
                    SessionStore.Entry prev=byBase.get(base);
                    if(prev==null||(e.name.endsWith(".json")&&!prev.name.endsWith(".json")))byBase.put(base,e);
                }
                for(SessionStore.Entry e:byBase.values()){
                    if(generation!=historyRefreshGeneration)return;
                    File f=SessionStore.virtual(e.name);
                    items.add(new HistoryItem(f,readCachedHistoryMeta(f),e.size,e.modified));
                }
            }
            Collections.sort(items,(a,b)->Long.compare(historySortKey(b),historySortKey(a)));
            saveMetaDisk(items);
            boolean liveFound=!liveService;
            for(HistoryItem it:items){
                it.meta.live=it.meta.live&&!liveFound&&it.file.getName().endsWith(".json");
                if(it.meta.live)liveFound=true;
            }
            final int total=items.size();
            ArrayList<HistoryItem> shown=new ArrayList<>();
            final String[] qt=SearchUtil.tokens(query);
            if(qt.length==0)shown.addAll(items);
            else{
                int[][] tr=new int[qt.length][];
                for(int i=0;i<qt.length;i++)tr[i]=SearchUtil.parseTime(qt[i]);
                for(HistoryItem it:items){
                    if(generation!=historyRefreshGeneration)return;
                    it.query=query;
                    if(scoreSession(it,qt,tr))shown.add(it);
                }
                // Best match first, ties newest first (the list is already newest first; sort is stable).
                Collections.sort(shown,(a,b)->a.score!=b.score?Integer.compare(b.score,a.score):Long.compare(historySortKey(b),historySortKey(a)));
            }
            historyHandler.post(()->{
                if(generation!=historyRefreshGeneration)return;
                historyShownQuery=query;
                historyItems.clear();historyItems.addAll(shown);historyAdapter.notifyDataSetChanged();
                if(historyResultCount!=null)historyResultCount.setText(query.isEmpty()?total+" sessioner":shown.size()+" av "+total+" sessioner matchar • bäst först");
                if(total==0)historyEmpty.setText("Inga sessioner ännu\n\nStarta en session så visas JSON-filerna här.");
                else historyEmpty.setText("Inget matchade sökningen.\n\nProva ett ord, ett datum (19 okt, 2026-10-19, måndag) eller en tid (14:30).");
                historyEmpty.setVisibility(shown.isEmpty()?View.VISIBLE:View.GONE);
            });
        });
    }

    private long historySortKey(HistoryItem it){return it.meta.startEpoch>0?it.meta.startEpoch:it.modified;}

    static final int K_DATE=1,K_TEXT=2,K_TIME=4,K_FUZZY=8;

    private String hintFor(HistoryItem it){
        ArrayList<String> p=new ArrayList<>();
        if((it.kind&K_DATE)!=0)p.add("datum");
        if((it.kind&K_TIME)!=0)p.add("tid");
        if((it.kind&K_TEXT)!=0)p.add("text ("+it.hits+")");
        if((it.kind&K_FUZZY)!=0)p.add("liknande ord");
        return android.text.TextUtils.join(" + ",p);
    }

    /** Folded full text of a session, cached in memory (bounded) and keyed by file stamp. History thread only. */
    private final LinkedHashMap<String,Object[]> textCache=new LinkedHashMap<>(64,0.75f,true);
    private long textCacheChars;
    private static final long TEXT_CACHE_MAX_CHARS=8_000_000L;

    private String foldedText(HistoryItem it){
        String key=it.file.getAbsolutePath();
        Object[] c=textCache.get(key);
        if(c!=null&&(Long)c[0]==it.modified&&(Long)c[1]==it.size)return (String)c[2];
        if(c!=null){textCacheChars-=((String)c[2]).length();textCache.remove(key);}
        String body=readUtf8(it.file),folded;
        if(it.file.getName().endsWith(".json")){
            StringBuilder sb=new StringBuilder();
            try{JSONArray seg=new JSONObject(body).optJSONArray("segments");
                if(seg!=null)for(int i=0;i<seg.length();i++){JSONObject o=seg.optJSONObject(i);if(o!=null)sb.append(o.optString("text","")).append('\n');}
            }catch(Exception e){}
            folded=SearchUtil.fold(sb.toString());
        }else folded=SearchUtil.fold(body);
        textCache.put(key,new Object[]{it.modified,it.size,folded});textCacheChars+=folded.length();
        Iterator<Map.Entry<String,Object[]>> ei=textCache.entrySet().iterator();
        while(textCacheChars>TEXT_CACHE_MAX_CHARS&&ei.hasNext()){
            Map.Entry<String,Object[]> e=ei.next();
            if(e.getKey().equals(key))continue;
            textCacheChars-=((String)e.getValue()[2]).length();ei.remove();
        }
        return folded;
    }

    /** Scores one session for the query (all tokens must match, by date, clock time or text).
     * Date hits: exact 1000, month/weekday name prefix 600, partial date 400. Text: whole-word
     * 500+5/hit, substring 100+1/hit. Clock time inside the session: 300 (explicit) / 150 (bare hour). */
    private boolean scoreSession(HistoryItem it,String[] qt,int[][] tr){
        HistoryMeta h=it.meta;
        String text=foldedText(it);
        HashSet<String> exact=new HashSet<>();String month="",weekday="",isoAll="";int sod=0;
        if(h.startEpoch>0){
            Calendar c=Calendar.getInstance();c.setTimeInMillis(h.startEpoch);
            int y=c.get(Calendar.YEAR),mo=c.get(Calendar.MONTH)+1,d=c.get(Calendar.DAY_OF_MONTH);
            String dd=SearchUtil.pad2(d),mm=SearchUtil.pad2(mo);
            month=SearchUtil.MONTHS[mo-1];weekday=SearchUtil.WEEKDAYS[(c.get(Calendar.DAY_OF_WEEK)+5)%7];
            String iso=y+"-"+mm+"-"+dd,compact=""+y+mm+dd;
            isoAll=iso+" "+compact+" "+dd+"/"+mm+" "+dd+"."+mm;
            Collections.addAll(exact,String.valueOf(d),dd,String.valueOf(y),iso,compact,d+"/"+mo,dd+"/"+mm,d+"."+mo,dd+"."+mm,dd+"-"+mm,y+"-"+mm,""+y+mm,month,weekday,month.substring(0,3),weekday.substring(0,3));
            if(month.equals("september"))exact.add("sept");
            sod=SearchUtil.sod(h.startEpoch);
        }
        int total=0,kind=0,hits=0;
        long durSec=h.durMs/1000;
        for(int i=0;i<qt.length;i++){
            String t=qt[i];int s=0;
            if(h.startEpoch>0){
                boolean hasDigit=false;for(int k=0;k<t.length();k++)if(Character.isDigit(t.charAt(k))){hasDigit=true;break;}
                if(exact.contains(t)){s+=1000;kind|=K_DATE;}
                else if(t.length()>=3&&!hasDigit&&(month.startsWith(t)||weekday.startsWith(t))){s+=600;kind|=K_DATE;}
                else if(hasDigit&&(t.length()>=6||t.indexOf('-')>=0||t.indexOf('/')>=0||t.indexOf('.')>=0)&&isoAll.contains(t)){s+=400;kind|=K_DATE;}
                if(tr[i]!=null&&SearchUtil.spanCovers(sod,durSec,tr[i][0],tr[i][1])){s+=tr[i][2]==1?300:150;kind|=K_TIME;}
            }
            int[] ch=SearchUtil.countHits(text,t);
            if(ch[0]>0){s+=ch[1]>0?500+5*Math.min(ch[1],99):100+Math.min(ch[0],99);kind|=K_TEXT;hits+=ch[0];}
            if(s==0&&t.length()>=5&&!Character.isDigit(t.charAt(0))){
                for(String word:SearchUtil.fold(h.preview).split("[^\\p{L}\\p{N}]+")){
                    if(!word.isEmpty()&&Math.abs(word.length()-t.length())<=2&&levenshtein(t,word)<=Math.max(1,Math.min(2,t.length()/4))){s+=50;kind|=K_FUZZY;break;}
                }
            }
            if(s==0)return false;
            total+=s;
        }
        it.score=total;it.kind=kind;it.hits=hits;
        return true;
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
        if(h.live){Toast.makeText(this,"Sessionen pågår – stoppa inspelningen först",Toast.LENGTH_LONG).show();return;}
        new AlertDialog.Builder(this).setTitle("Radera session?").setMessage(h.dateLabel+" • "+h.timeLabel+"\n\nJSON och eventuell äldre SRT tas bort från telefonen. Det går inte att ångra.").setNegativeButton("AVBRYT",null).setPositiveButton("RADERA",(d,w)->deleteSession(session)).show();
    }

    private void deleteSession(File session){
        if(session==null||!hasSession(session.getName()))return;
        String base=baseName(session);
        File json=SessionStore.virtual(base+".json");
        File srt=SessionStore.virtual(base+".srt");
        boolean jsonDeleted=!hasSession(json.getName())||SessionStore.delete(this,json.getName());
        boolean srtDeleted=!hasSession(srt.getName())||SessionStore.delete(this,srt.getName());
        invalidateHistoryMeta(json);invalidateHistoryMeta(srt);
        if(jsonDeleted&&srtDeleted)Toast.makeText(this,"Session raderad",Toast.LENGTH_SHORT).show();
        else Toast.makeText(this,"Kunde inte radera alla sessionsfiler",Toast.LENGTH_SHORT).show();
        refreshHistory();
    }

    private String baseName(File file){
        String name=file==null?"":file.getName();
        int dot=name.lastIndexOf('.');
        return dot>0?name.substring(0,dot):name;
    }

    private final java.util.concurrent.ConcurrentHashMap<String,SessionStore.Entry> entryByName=new java.util.concurrent.ConcurrentHashMap<>();
    private boolean hasSession(String name){return SessionStore.find(this,name)!=null;}

    private static class HistoryMeta{
        String dateLabel="Okänt datum",timeLabel="lokal session",durationLabel="okänd längd",preview="";
        int wordCount=0,lines=0; long startEpoch,durMs; boolean qualityGood=true,live; String qualityLabel="✓ stabil";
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
        h.wordCount=source.wordCount; h.lines=source.lines; h.startEpoch=source.startEpoch; h.durMs=source.durMs; h.qualityGood=source.qualityGood;
        h.live=source.live; h.qualityLabel=source.qualityLabel;
        return h;
    }

    /** Labels are derived from the stored epoch at read time, in the device's current time zone. */
    private void applyLocalLabels(HistoryMeta h){
        if(h.startEpoch<=0)return;
        Date d=new Date(h.startEpoch);
        h.dateLabel=new java.text.SimpleDateFormat("d MMMM yyyy",new Locale("sv","SE")).format(d);
        h.timeLabel=new java.text.SimpleDateFormat("HH:mm",Locale.US).format(d);
    }

    private HistoryMeta readCachedHistoryMeta(File session){
        if(session==null)return new HistoryMeta();
        String key=session.getAbsolutePath();
        SessionStore.Entry entry=entryByName.get(session.getName());
        if(entry==null)entry=SessionStore.find(this,session.getName());
        long modified=entry==null?0:entry.modified, length=entry==null?0:entry.size;
        HistoryCacheEntry cached=historyMetaCache.get(key);
        HistoryMeta out;
        if(cached!=null&&cached.modified==modified&&cached.length==length)out=copyHistoryMeta(cached.meta);
        else{
            HistoryMeta parsed=readHistoryMeta(session);
            historyMetaCache.put(key,new HistoryCacheEntry(modified,length,parsed));
            metaDirty=true;
            out=copyHistoryMeta(parsed);
        }
        applyLocalLabels(out);
        return out;
    }

    private volatile boolean metaDiskLoaded,metaDirty;
    /** The lightweight metadata cache survives restarts, so 365+ sessions are not re-parsed on every launch. */
    private synchronized void loadMetaDisk(){
        if(metaDiskLoaded)return;
        metaDiskLoaded=true;
        try{
            String b;try{b=new String(java.nio.file.Files.readAllBytes(new File(getFilesDir(),"history_meta.json").toPath()),"UTF-8");}catch(Exception e){b="";}if(b.isEmpty())return;
            JSONObject o=new JSONObject(b);
            for(Iterator<String> it=o.keys();it.hasNext();){
                String k=it.next();JSONObject e=o.getJSONObject(k);if(!e.has("x"))continue;HistoryMeta h=new HistoryMeta();h.durMs=e.optLong("x");
                h.startEpoch=e.optLong("e");h.wordCount=e.optInt("w");h.lines=e.optInt("n");h.durationLabel=e.optString("d");h.preview=e.optString("p");
                h.qualityGood=e.optBoolean("g",true);h.qualityLabel=e.optString("q");h.live=e.optBoolean("a");
                historyMetaCache.put(k,new HistoryCacheEntry(e.optLong("m"),e.optLong("l"),h));
            }
        }catch(Exception ignored){}
    }

    private synchronized void saveMetaDisk(List<HistoryItem> items){
        // Prune entries for deleted files; write only when something changed.
        HashSet<String> keep=new HashSet<>();for(HistoryItem it:items)keep.add(it.file.getAbsolutePath());
        for(String k:new ArrayList<>(historyMetaCache.keySet()))if(!keep.contains(k)){historyMetaCache.remove(k);metaDirty=true;}
        if(!metaDirty)return;
        metaDirty=false;
        try{
            JSONObject o=new JSONObject();
            for(Map.Entry<String,HistoryCacheEntry> en:historyMetaCache.entrySet()){
                HistoryCacheEntry c=en.getValue();HistoryMeta h=c.meta;
                o.put(en.getKey(),new JSONObject().put("m",c.modified).put("l",c.length).put("e",h.startEpoch).put("x",h.durMs).put("w",h.wordCount).put("n",h.lines)
                    .put("d",h.durationLabel).put("p",h.preview).put("g",h.qualityGood).put("q",h.qualityLabel).put("a",h.live));
            }
            writeAtomic(new File(getFilesDir(),"history_meta.json"),o.toString());
        }catch(Exception ignored){}
    }

    private void invalidateHistoryMeta(File f){if(f!=null){historyMetaCache.remove(f.getAbsolutePath());metaDirty=true;}}

    private void writeAtomic(File target,String content) throws java.io.IOException{
        File temp=new File(target.getParentFile(),target.getName()+".edit.tmp");
        try(java.io.FileOutputStream o=new java.io.FileOutputStream(temp)){o.write(content.getBytes("UTF-8"));o.flush();o.getFD().sync();}
        try{java.nio.file.Files.move(temp.toPath(),target.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING,java.nio.file.StandardCopyOption.ATOMIC_MOVE);}
        catch(Exception e){if(!temp.renameTo(target))throw new java.io.IOException("Kunde inte ersätta filen",e);}
    }

    private HistoryMeta readHistoryMeta(File session){
        HistoryMeta h=new HistoryMeta();
        String body=readUtf8(session);
        String meta=session.getName().endsWith(".json")?body:readUtf8(new File(session.getParentFile(),baseName(session)+".json"));
        if(session.getName().endsWith(".json")){
            try{
                JSONObject root=new JSONObject(body);
                h.live="active".equals(root.optString("status"));
                h.startEpoch=root.optLong("started_at_epoch_ms",0);
                JSONObject quality=root.optJSONObject("quality");
                JSONArray segments=root.optJSONArray("segments");
                long lastCs=0;StringBuilder preview=new StringBuilder();
                if(segments!=null)for(int i=0;i<segments.length();i++){
                    JSONObject segment=segments.optJSONObject(i);if(segment==null)continue;
                    lastCs=Math.max(lastCs,segment.optLong("stop",0));
                    String text=segment.optString("text","").trim();
                    if(segment.has("speaker"))text="Person "+(segment.optInt("speaker",0)+1)+": "+text;
                    if(!text.isEmpty())h.lines++;
                    h.wordCount+=countWords(text);
                    if(preview.length()<180&&!text.isEmpty()){if(preview.length()>0)preview.append(' ');preview.append(text);}
                }
                if(lastCs>0){h.durMs=lastCs*10;h.durationLabel=formatDuration(lastCs*10);}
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
            if(last>=0){h.durMs=last;h.durationLabel=formatDuration(last);}
            String[] blocks=body.split("\\r?\\n\\s*\\r?\\n");
            StringBuilder preview=new StringBuilder();
            for(String block:blocks){
                String[] lines=block.trim().split("\\r?\\n");
                if(lines.length<2)continue;
                int textStart=lines[0].matches("\\d+")?2:1;
                for(int i=textStart;i<lines.length;i++){
                    String line=lines[i].trim();
                    if(line.isEmpty()||line.matches("\\d{2}:\\d{2}:\\d{2},\\d{3}.*"))continue;
                    h.wordCount+=countWords(line);h.lines++;
                    if(preview.length()<180){if(preview.length()>0)preview.append(' ');preview.append(line);}
                }
            }
            h.preview=preview.toString().replaceAll("\\s+"," ").trim();
            if(h.preview.length()>180)h.preview=h.preview.substring(0,180).trim()+"…";
        }
        if(h.startEpoch<=0){
            // Older sessions: the file name holds the local start time.
            java.util.regex.Matcher fileStamp=java.util.regex.Pattern.compile("session-(\\d{8}-\\d{6})").matcher(session.getName());
            if(fileStamp.find()){
                try{h.startEpoch=new java.text.SimpleDateFormat("yyyyMMdd-HHmmss",Locale.US).parse(fileStamp.group(1)).getTime();}catch(Exception ignored){}
            }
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
        if(f==null)return "";
        SessionStore.Entry e=entryByName.get(f.getName());
        try{if(e!=null)return new String(SessionStore.read(this,e.uri),"UTF-8");}catch(Exception ex){}
        return SessionStore.readUtf8(this,f.getName());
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

    /** Session detail: the whole transcript is parsed once off the UI thread and shown in a
     * virtualised ListView (only visible rows exist as views), so the user can scroll from the
     * newest line back to the very first one without paging or lag. Row timestamps are local time. */
    private void showTranscript(File file,String searchQuery,int openMode){
        final boolean editable=file.getName().endsWith(".json");
        final ArrayList<TranscriptCue> cues=new ArrayList<>();
        final HashSet<TranscriptCue> selected=new HashSet<>();
        final boolean[] selectMode={false};
        final long[] epoch={0};
        final int[] highlight={-1};
        final int[][] mt={new int[0]};final int[] mpos={-1},mmode={0},sgen={0},forced={0};final String[][] toks={new String[0]};
        final boolean[] suppress={false},firstJump={false};
        @SuppressWarnings("unchecked") final java.util.function.Consumer<Boolean>[] doSearch=new java.util.function.Consumer[1];
        final java.text.SimpleDateFormat fullFmt=new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.US),timeFmt=new java.text.SimpleDateFormat("HH:mm:ss",Locale.US);
        Dialog dialog=new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setPadding(dp(16),dp(12),dp(16),dp(10));root.setBackgroundColor(bg);
        LinearLayout top=new LinearLayout(this);top.setGravity(Gravity.CENTER_VERTICAL);
        TextView close=text("‹",38,white);close.setGravity(Gravity.CENTER);close.setContentDescription("Stäng transkript");top.addView(close,new LinearLayout.LayoutParams(dp(48),dp(52)));
        LinearLayout heading=new LinearLayout(this);heading.setOrientation(LinearLayout.VERTICAL);heading.setPadding(dp(4),0,dp(8),0);heading.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        TextView headingTitle=label("…",19,white);headingTitle.setTypeface(Typeface.DEFAULT,Typeface.BOLD);headingTitle.setPadding(0,0,0,dp(3));heading.addView(headingTitle);
        TextView headingInfo=label("Läser …",12,muted);heading.addView(headingInfo);
        top.addView(heading);
        Button select=actionButton("MARKERA",panel2);select.setTextSize(11);select.setVisibility(editable?View.VISIBLE:View.GONE);top.addView(select,new LinearLayout.LayoutParams(dp(86),dp(42)));
        Button copy=actionButton("KOPIERA",panel2);copy.setTextSize(11);copy.setContentDescription("Kopiera transkript");LinearLayout.LayoutParams cpp=new LinearLayout.LayoutParams(dp(86),dp(42));cpp.setMargins(dp(6),0,0,0);top.addView(copy,cpp);
        root.addView(top,new LinearLayout.LayoutParams(-1,dp(58)));
        TextView sub=label("",12,muted);sub.setPadding(dp(52),0,0,dp(6));root.addView(sub);
        final EditText search=new EditText(this);search.setSingleLine(true);search.setTextSize(15);search.setTextColor(white);search.setHintTextColor(muted);search.setHint("Sök ord eller tid …");
        search.setInputType(android.text.InputType.TYPE_CLASS_TEXT);search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);search.setPadding(dp(14),0,dp(38),0);search.setBackground(shape(panel2,13));
        FrameLayout searchFrame=new FrameLayout(this);searchFrame.addView(search,new FrameLayout.LayoutParams(-1,-1));
        TextView sClear=text("×",24,muted);sClear.setGravity(Gravity.CENTER);sClear.setContentDescription("Rensa sökning i sessionen");sClear.setVisibility(View.GONE);searchFrame.addView(sClear,new FrameLayout.LayoutParams(dp(38),-1,Gravity.END));
        LinearLayout searchRow=new LinearLayout(this);searchRow.setGravity(Gravity.CENTER_VERTICAL);
        searchRow.addView(searchFrame,new LinearLayout.LayoutParams(0,dp(44),1));
        final TextView cnt=text("",12,muted);cnt.setGravity(Gravity.CENTER);cnt.setMinWidth(dp(66));cnt.setPadding(dp(4),0,dp(4),0);searchRow.addView(cnt,new LinearLayout.LayoutParams(-2,dp(44)));
        TextView sPrev=text("▲",16,white);sPrev.setGravity(Gravity.CENTER);sPrev.setContentDescription("Föregående träff");sPrev.setBackground(shape(panel2,12));
        TextView sNext=text("▼",16,white);sNext.setGravity(Gravity.CENTER);sNext.setContentDescription("Nästa träff");sNext.setBackground(shape(panel2,12));
        LinearLayout.LayoutParams pp=new LinearLayout.LayoutParams(dp(42),dp(44));pp.setMargins(0,0,dp(6),0);searchRow.addView(sPrev,pp);searchRow.addView(sNext,new LinearLayout.LayoutParams(dp(42),dp(44)));
        LinearLayout.LayoutParams srp=new LinearLayout.LayoutParams(-1,-2);srp.setMargins(0,0,0,dp(10));root.addView(searchRow,srp);

        ListView lv=new ListView(this);lv.setDivider(null);lv.setDividerHeight(0);lv.setSelector(new ColorDrawable(Color.TRANSPARENT));lv.setCacheColorHint(Color.TRANSPARENT);lv.setFastScrollEnabled(true);lv.setClipToPadding(false);lv.setPadding(0,dp(2),0,dp(78));
        TextView empty=label("(ingen text ännu)",17,muted);empty.setPadding(dp(16),dp(22),dp(16),dp(22));empty.setBackground(shape(panel,16));empty.setVisibility(View.GONE);
        FrameLayout viewport=new FrameLayout(this);
        viewport.addView(lv,new FrameLayout.LayoutParams(-1,-1));viewport.addView(empty,new FrameLayout.LayoutParams(-1,-2));
        TextView jumpEnd=text("↓",25,white);jumpEnd.setGravity(Gravity.CENTER);jumpEnd.setContentDescription("Hoppa till slutet");jumpEnd.setBackground(shape(Color.rgb(47,91,83),28));
        FrameLayout.LayoutParams jumpParams=new FrameLayout.LayoutParams(dp(54),dp(54),Gravity.BOTTOM|Gravity.END);jumpParams.setMargins(0,0,dp(12),dp(12));viewport.addView(jumpEnd,jumpParams);
        TextView jumpTop=text("↑",25,white);jumpTop.setGravity(Gravity.CENTER);jumpTop.setContentDescription("Hoppa till början");jumpTop.setBackground(shape(Color.rgb(47,91,83),28));
        FrameLayout.LayoutParams topParams=new FrameLayout.LayoutParams(dp(54),dp(54),Gravity.BOTTOM|Gravity.END);topParams.setMargins(0,0,dp(12),dp(72));viewport.addView(jumpTop,topParams);
        root.addView(viewport,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout selBar=new LinearLayout(this);selBar.setVisibility(View.GONE);selBar.setPadding(0,dp(8),0,0);
        Button selCancel=actionButton("AVBRYT",panel2);Button selDelete=actionButton("RADERA (0)",Color.rgb(76,45,48));
        LinearLayout.LayoutParams sb1=new LinearLayout.LayoutParams(0,dp(48),1);sb1.setMargins(0,0,dp(8),0);selBar.addView(selCancel,sb1);selBar.addView(selDelete,new LinearLayout.LayoutParams(0,dp(48),1));
        root.addView(selBar,new LinearLayout.LayoutParams(-1,-2));

        final Runnable updateInfo=()->{
            if(selectMode[0]){sub.setText(selected.size()+" markerade • tryck på rader för att markera");selDelete.setText("RADERA ("+selected.size()+")");}
            else sub.setText((editable?"JSON":"SRT")+"  •  "+cues.size()+" rader"+(editable?"  •  tryck en rad för att redigera eller radera":" (skrivskyddad)"));
            empty.setVisibility(cues.isEmpty()&&headingTitle.getText().length()>1?View.VISIBLE:View.GONE);
        };
        final BaseAdapter ad=new BaseAdapter(){
            @Override public int getCount(){return cues.size();}
            @Override public Object getItem(int i){return cues.get(i);}
            @Override public long getItemId(int i){return i;}
            @Override public View getView(int i,View cv,ViewGroup parent){
                LinearLayout card;TextView time,tx;
                if(cv==null){
                    LinearLayout wrap=new LinearLayout(MainActivity.this);wrap.setPadding(0,0,0,dp(10));
                    card=card();card.setPadding(dp(14),dp(11),dp(14),dp(12));wrap.addView(card,new LinearLayout.LayoutParams(-1,-2));
                    time=label("",12,accent);time.setTypeface(Typeface.DEFAULT,Typeface.BOLD);time.setPadding(0,0,0,dp(6));card.addView(time);
                    tx=label("",17,white);tx.setLineSpacing(0,1.05f);tx.setPadding(0,0,0,0);card.addView(tx);
                    wrap.setTag(new Object[]{card,time,tx});cv=wrap;
                }
                Object[] t=(Object[])cv.getTag();card=(LinearLayout)t[0];time=(TextView)t[1];tx=(TextView)t[2];
                TranscriptCue c=cues.get(i);
                time.setText(epoch[0]>0?fullFmt.format(new Date(epoch[0]+c.startCs*10))+"  →  "+timeFmt.format(new Date(epoch[0]+c.stopCs*10)):clock(c.startCs)+"  →  "+clock(c.stopCs));
                if(mmode[0]==1&&toks[0].length>0)tx.setText(highlightText(c,toks[0],i==highlight[0]));else tx.setText(c.text);
                card.setBackground(shape(selected.contains(c)?Color.rgb(47,91,83):i==highlight[0]?Color.rgb(39,66,59):panel,16));
                return cv;
            }
        };
        lv.setAdapter(ad);
        final Runnable exitSelect=()->{selectMode[0]=false;selected.clear();select.setText("MARKERA");selBar.setVisibility(View.GONE);ad.notifyDataSetChanged();};
        final Runnable[] afterDelete={null};
        final java.util.function.BiConsumer<List<TranscriptCue>,String> apply=(targets,newText)->applySessionEdit(file,targets,newText,()->{
            if(newText==null){cues.removeAll(targets);highlight[0]=-1;}
            else for(TranscriptCue c:targets)c.setRaw(newText);
            exitSelect.run();updateInfo.run();ad.notifyDataSetChanged();
            if(doSearch[0]!=null)doSearch[0].accept(false);
            if(cues.isEmpty()&&newText==null&&afterDelete[0]!=null)afterDelete[0].run();
        });
        afterDelete[0]=()->{
            if(isCaptureServiceRunning()&&readCachedHistoryMeta(file).live)return;   // live session keeps going
            new AlertDialog.Builder(this).setTitle("Sessionen är tom").setMessage("Alla rader är raderade. Radera hela sessionen också?").setNegativeButton("BEHÅLL",null)
                .setPositiveButton("RADERA SESSION",(d,w)->{deleteSession(file);dialog.dismiss();}).show();
        };
        final java.util.function.Consumer<TranscriptCue> confirmDeleteCue=c->new AlertDialog.Builder(this).setTitle("Radera rad?").setMessage(c.text+"\n\nDet går inte att ångra.")
            .setNegativeButton("AVBRYT",null).setPositiveButton("RADERA",(d,w)->apply.accept(Collections.singletonList(c),null)).show();
        final java.util.function.Consumer<TranscriptCue> editCue=c->{
            EditText et=new EditText(this);et.setText(c.raw.trim());et.setSelection(et.getText().length());et.setMinLines(3);et.setGravity(Gravity.TOP|Gravity.START);
            et.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE|android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            FrameLayout fl=new FrameLayout(this);fl.setPadding(dp(20),dp(8),dp(20),0);fl.addView(et);
            new AlertDialog.Builder(this).setTitle("Redigera rad").setView(fl).setNegativeButton("AVBRYT",null).setPositiveButton("SPARA",(d,w)->{
                String nt=et.getText().toString().trim();
                if(nt.isEmpty()){Toast.makeText(this,"Texten kan inte vara tom – använd Radera",Toast.LENGTH_SHORT).show();return;}
                if(nt.equals(c.raw.trim()))return;
                apply.accept(Collections.singletonList(c),nt);
            }).show();
        };
        lv.setOnItemClickListener((p,v,i,id)->{
            if(i>=cues.size())return;
            TranscriptCue c=cues.get(i);
            if(selectMode[0]){if(!selected.remove(c))selected.add(c);updateInfo.run();ad.notifyDataSetChanged();return;}
            if(!editable){copyText(c.text);return;}
            new AlertDialog.Builder(this).setTitle(epoch[0]>0?fullFmt.format(new Date(epoch[0]+c.startCs*10)):clock(c.startCs)).setItems(new CharSequence[]{"Redigera","Radera","Markera flera","Kopiera"},(d,which)->{
                if(which==0)editCue.accept(c);
                else if(which==1)confirmDeleteCue.accept(c);
                else if(which==2){selectMode[0]=true;selected.add(c);select.setText("KLAR");selBar.setVisibility(View.VISIBLE);updateInfo.run();ad.notifyDataSetChanged();}
                else copyText(c.text);
            }).show();
        });
        lv.setOnItemLongClickListener((p,v,i,id)->{
            if(!editable||selectMode[0]||i>=cues.size())return false;
            selectMode[0]=true;selected.add(cues.get(i));select.setText("KLAR");selBar.setVisibility(View.VISIBLE);updateInfo.run();ad.notifyDataSetChanged();return true;
        });
        select.setOnClickListener(v->{if(selectMode[0])exitSelect.run();else{selectMode[0]=true;select.setText("KLAR");selBar.setVisibility(View.VISIBLE);}updateInfo.run();});
        selCancel.setOnClickListener(v->{exitSelect.run();updateInfo.run();});
        selDelete.setOnClickListener(v->{
            if(selected.isEmpty())return;
            ArrayList<TranscriptCue> targets=new ArrayList<>(selected);
            new AlertDialog.Builder(this).setTitle("Radera "+targets.size()+" rader?").setMessage("Det går inte att ångra.").setNegativeButton("AVBRYT",null)
                .setPositiveButton("RADERA",(d,w)->apply.accept(targets,null)).show();
        });
        final java.util.function.IntFunction<String> cueClock=i->{TranscriptCue c=cues.get(i);return epoch[0]>0?timeFmt.format(new Date(epoch[0]+c.startCs*10)):clock(c.startCs);};
        doSearch[0]=jump->{
            final int gen=++sgen[0];
            final String q=search.getText().toString().trim();
            if(q.isEmpty()){mt[0]=new int[0];mpos[0]=-1;mmode[0]=0;toks[0]=new String[0];highlight[0]=-1;cnt.setText("");ad.notifyDataSetChanged();return;}
            final int fm=forced[0];final long ep=epoch[0];
            final ArrayList<TranscriptCue> snap=new ArrayList<>(cues);
            detailExecutor.execute(()->{
                String[] tk=SearchUtil.tokens(q);
                int[] tr=SearchUtil.parseTime(q);
                int[] all=textMatches(snap,tk,true);
                if(all.length==0)all=textMatches(snap,tk,false);
                final int mode=tr!=null&&(fm==2||(fm!=1&&(tr[2]==1||all.length==0)))?2:1;
                int ti=-1;
                if(mode==2&&ep>0){
                    long bestD=Long.MAX_VALUE;
                    for(int i=0;i<snap.size()&&bestD>0;i++){
                        TranscriptCue c=snap.get(i);int s=SearchUtil.sod(ep+c.startCs*10);
                        long d=SearchUtil.rangeDistance(s,s+Math.max(0,(c.stopCs-c.startCs)/100),tr[0],tr[1]);
                        if(d<bestD){bestD=d;ti=i;}
                    }
                }
                final int[] fin=mode==1?all:ti>=0?new int[]{ti}:new int[0];
                final String[] ftk=tk;
                runOnUiThread(()->{
                    if(gen!=sgen[0]||!dialog.isShowing())return;
                    mmode[0]=mode;toks[0]=mode==1?ftk:new String[0];mt[0]=fin;
                    mpos[0]=fin.length==0?-1:jump?0:Math.max(0,Math.min(mpos[0],fin.length-1));
                    int idx=mpos[0]>=0?fin[mpos[0]]:-1;
                    highlight[0]=idx;
                    if(mode==1)cnt.setText(fin.length==0?"0 träffar":(mpos[0]+1)+" av "+fin.length);
                    else cnt.setText(idx>=0&&idx<cues.size()?"närmast "+cueClock.apply(idx):epoch[0]>0?"inga rader":"ingen klocktid");
                    ad.notifyDataSetChanged();
                    if(jump){if(idx>=0)lv.setSelectionFromTop(idx,dp(18));else if(firstJump[0])lv.setSelection(0);}
                    firstJump[0]=false;
                });
            });
        };
        final java.util.function.IntConsumer step=d->{
            if(mmode[0]==1){
                int n=mt[0].length;if(n==0)return;
                mpos[0]=((mpos[0]+d)%n+n)%n;highlight[0]=mt[0][mpos[0]];cnt.setText((mpos[0]+1)+" av "+n);
            }else if(mmode[0]==2&&highlight[0]>=0&&!cues.isEmpty()){
                highlight[0]=Math.max(0,Math.min(cues.size()-1,highlight[0]+d));mt[0]=new int[]{highlight[0]};cnt.setText("närmast "+cueClock.apply(highlight[0]));
            }else return;
            ad.notifyDataSetChanged();lv.setSelectionFromTop(highlight[0],dp(18));
        };
        final Runnable debounce=()->doSearch[0].accept(true);
        search.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int a,int b,int c){}public void onTextChanged(CharSequence s,int a,int b,int c){
            sClear.setVisibility(s.length()>0?View.VISIBLE:View.GONE);
            if(suppress[0])return;
            forced[0]=0;root.removeCallbacks(debounce);root.postDelayed(debounce,250);
        }public void afterTextChanged(Editable e){}});
        search.setOnEditorActionListener((v,a,e)->{step.accept(1);return true;});
        sNext.setOnClickListener(v->step.accept(1));sPrev.setOnClickListener(v->step.accept(-1));
        sClear.setOnClickListener(v->search.setText(""));
        jumpEnd.setOnClickListener(v->lv.setSelection(Math.max(0,cues.size()-1)));
        jumpTop.setOnClickListener(v->lv.setSelection(0));
        close.setOnClickListener(v->dialog.dismiss());
        copy.setOnClickListener(v->copyTranscript(cues));
        root.setFocusableInTouchMode(true);root.requestFocus();
        dialog.setContentView(root);dialog.show();
        Window w=dialog.getWindow();
        if(w!=null){w.setBackgroundDrawable(new ColorDrawable(bg));w.setLayout(-1,-1);w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);w.setStatusBarColor(bg);w.setNavigationBarColor(bg);}

        detailExecutor.execute(()->{
            try{
                String body=readUtf8(file);
                HistoryMeta h=readCachedHistoryMeta(file);
                List<TranscriptCue> parsed=editable?parseJsonCues(body):parseCues(body);
                runOnUiThread(()->{
                    if(!dialog.isShowing())return;
                    epoch[0]=h.startEpoch;
                    cues.addAll(parsed);
                    headingTitle.setText(h.dateLabel+" • "+h.timeLabel);headingInfo.setText(h.durationLabel+"  •  "+h.wordCount+" ord");
                    updateInfo.run();ad.notifyDataSetChanged();
                    // Search hit (text/time), start of file (date-only match), else the newest line.
                    if(openMode==1||openMode==2){
                        forced[0]=openMode;suppress[0]=true;search.setText(searchQuery);suppress[0]=false;
                        firstJump[0]=true;doSearch[0].accept(true);
                    }else if(openMode==3)lv.setSelection(0);
                    else lv.setSelection(Math.max(0,cues.size()-1));
                });
            }catch(Exception e){runOnUiThread(()->{dialog.dismiss();new AlertDialog.Builder(this).setTitle("Kunde inte läsa sessionen").setMessage(String.valueOf(e.getMessage())).setPositiveButton("OK",null).show();});}
        });
    }

    private final Object fileEditLock=new Object();

    /** Applies an edit/delete off the UI thread. newText==null deletes. Segments are matched by
     * (start, stop, original text), never by index, so concurrent appends cannot shift the target. */
    private void applySessionEdit(File file,List<TranscriptCue> targets,String newText,Runnable onOk){
        final ArrayList<TranscriptCue> t=new ArrayList<>(targets);
        detailExecutor.execute(()->{
            int n;
            try{n=editSessionFile(file,t,newText);}catch(Exception e){n=-2;}
            final int applied=n;
            runOnUiThread(()->{
                invalidateHistoryMeta(file);refreshHistory();
                if(applied==t.size()){onOk.run();Toast.makeText(this,newText==null?"Raderat":"Sparat",Toast.LENGTH_SHORT).show();}
                else if(applied>=0)Toast.makeText(this,"Bara "+applied+" av "+t.size()+" rader kunde ändras – öppna sessionen igen",Toast.LENGTH_LONG).show();
                else Toast.makeText(this,"Kunde inte spara ändringen",Toast.LENGTH_LONG).show();
            });
        });
    }

    /** Live session: delegated to TranscriptionService (it owns the in-memory segment list and
     * rewrites the whole file on every append, so a direct file edit would be overwritten).
     * Any other session: rewritten here in the single Documents/Transcribe file (staged + truncate-write). */
    private int editSessionFile(File f,List<TranscriptCue> ts,String newText) throws Exception{
        int k=ts.size();long[] st=new long[k],sp=new long[k];String[] old=new String[k],nw=new String[k];
        for(int i=0;i<k;i++){TranscriptCue c=ts.get(i);st[i]=c.startCs;sp[i]=c.stopCs;old[i]=c.raw;nw[i]=newText;}
        int live=TranscriptionService.editLive(f,st,sp,old,nw);
        if(live!=-1)return live;
        synchronized(fileEditLock){
            JSONObject rootObj=new JSONObject(readUtf8(f));
            JSONArray segs=rootObj.optJSONArray("segments");if(segs==null)return 0;
            boolean[] used=new boolean[k];boolean[] drop=new boolean[segs.length()];int n=0;
            for(int i=0;i<segs.length();i++){
                JSONObject s=segs.optJSONObject(i);if(s==null)continue;
                for(int j=0;j<k;j++){
                    if(used[j]||s.optLong("start",0)!=st[j]||s.optLong("stop",0)!=sp[j]||!s.optString("text","").equals(old[j]))continue;
                    used[j]=true;n++;
                    if(newText==null)drop[i]=true;else s.put("text",newText);
                    break;
                }
            }
            if(n==0)return 0;
            JSONArray out=new JSONArray();
            for(int i=0;i<segs.length();i++)if(!drop[i])out.put(segs.get(i));
            rootObj.put("segments",out);
            SessionStore.writeFull(this,f.getName(),null,(rootObj.toString(2)+"\n").getBytes("UTF-8"));
            entryByName.remove(f.getName());
            return n;
        }
    }

    private int[] textMatches(List<TranscriptCue> cues,String[] tk,boolean all){
        int[] out=new int[cues.size()];int n=0;
        for(int i=0;i<out.length;i++){
            String f=cues.get(i).folded;boolean any=false,every=true;
            for(String t:tk){if(t.isEmpty())continue;if(f.contains(t))any=true;else every=false;}
            if(any&&(!all||every))out[n++]=i;
        }
        return Arrays.copyOf(out,n);
    }

    private CharSequence highlightText(TranscriptCue c,String[] tk,boolean current){
        android.text.SpannableString sp=null;String f=c.folded;
        if(f.length()!=c.text.length())return c.text;
        for(String t:tk){
            if(t.isEmpty())continue;
            int from=0;
            while((from=f.indexOf(t,from))>=0){
                if(sp==null)sp=new android.text.SpannableString(c.text);
                sp.setSpan(new android.text.style.BackgroundColorSpan(current?Color.rgb(255,196,61):Color.rgb(122,100,24)),from,from+t.length(),android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if(current)sp.setSpan(new android.text.style.ForegroundColorSpan(Color.BLACK),from,from+t.length(),android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                from+=t.length();
            }
        }
        return sp==null?c.text:sp;
    }

    private static class TranscriptCue{
        final long startCs,stopCs; final Integer speaker; String raw,text,folded="";
        TranscriptCue(long a,long b,String r,Integer sp){startCs=a;stopCs=b;speaker=sp;setRaw(r);}
        void setRaw(String r){raw=r;text=speaker==null?r.trim():"Person "+(speaker+1)+": "+r.trim();folded=SearchUtil.fold(text);}
    }

    private List<TranscriptCue> parseJsonCues(String body){
        List<TranscriptCue> out=new ArrayList<>();
        if(body==null||body.trim().isEmpty())return out;
        try{
            JSONArray segments=new JSONObject(body).optJSONArray("segments");
            if(segments==null)return out;
            for(int i=0;i<segments.length();i++){
                JSONObject segment=segments.optJSONObject(i);if(segment==null)continue;
                String raw=segment.optString("text","");if(raw.trim().isEmpty())continue;
                out.add(new TranscriptCue(segment.optLong("start",0),segment.optLong("stop",0),raw,segment.has("speaker")?segment.optInt("speaker",0):null));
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
            if(text.length()>0)out.add(new TranscriptCue(Math.max(0,parseSrtTime(times[0].trim()))/10,Math.max(0,parseSrtTime(times[1].trim()))/10,text.toString(),null));
        }
        return out;
    }

    private String clock(long centiseconds){
        long totalSeconds=Math.max(0,centiseconds/100);
        return String.format(Locale.US,"%02d:%02d:%02d",totalSeconds/3600,(totalSeconds/60)%60,totalSeconds%60);
    }

    private void copyText(String s){
        ClipboardManager cm=(ClipboardManager)getSystemService(CLIPBOARD_SERVICE);cm.setPrimaryClip(ClipData.newPlainText("Transcribe",s));
        Toast.makeText(this,"Kopierat",Toast.LENGTH_SHORT).show();
    }

    private void copyTranscript(List<TranscriptCue> cues){
        StringBuilder all=new StringBuilder();
        for(TranscriptCue cue:cues){if(all.length()>0)all.append("\n\n");all.append(cue.text);}
        copyText(all.toString());
    }

    @Override protected void onDestroy(){if(updates!=null)unregisterReceiver(updates);if(tts!=null)tts.shutdown();historyExecutor.shutdownNow();detailExecutor.shutdownNow();super.onDestroy();}
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g);if(r==42&&g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED)startCapture();}
}
