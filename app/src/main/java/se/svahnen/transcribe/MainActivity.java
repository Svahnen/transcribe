package se.svahnen.transcribe;

import android.app.AlertDialog;
import android.app.ActivityManager;
import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import java.io.File;
import java.util.*;

public class MainActivity extends AppCompatActivity {
    private Spinner modelMode;
    private TextView status, live, history, pageTitle, sessionHint;
    private Button captureToggle;
    private boolean captureRunning;
    private View livePage, historyPage, settingsPage;
    private LinearLayout pageHost;
    private BroadcastReceiver updates;
    private TextToSpeech tts;
    private final int bg=Color.rgb(12,15,20), panel=Color.rgb(24,29,37), panel2=Color.rgb(31,38,48);
    private final int white=Color.rgb(239,243,247), muted=Color.rgb(151,163,178), accent=Color.rgb(93,190,164);

    @Override public void onCreate(Bundle b){
        super.onCreate(b); getWindow().setStatusBarColor(bg); getWindow().setNavigationBarColor(bg);
        buildUi();
        updates=new BroadcastReceiver(){ public void onReceive(Context c,Intent i){
            String t=i.getStringExtra("type"), x=i.getStringExtra("text");
            if("PARTIAL".equals(t) && captureRunning){ status.setText(x==null||x.isEmpty()?"Pausar — väntar på tal":x); }
            else if("FINAL".equals(t)){ if(x!=null&&!x.isEmpty()) live.setText(x); if(captureRunning) status.setText("Aktiv • sparad lokalt"); refreshHistory(); }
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
        LinearLayout intro=card();intro.addView(label("Lokala sessioner",18,white));intro.addView(label("SRT + Vibe-kompatibel JSON sparas i Documents/Transcribe. Inga ljudfiler sparas.",13,muted));box.addView(intro,full(dp(88)));
        history=label("",14,white);history.setPadding(dp(16),dp(12),dp(16),dp(12));history.setBackground(shape(panel,18));history.setMovementMethod(android.text.method.ScrollingMovementMethod.getInstance());ScrollView s=new ScrollView(this);s.setPadding(0,dp(12),0,dp(8));s.addView(history);box.addView(s,new LinearLayout.LayoutParams(-1,0,1));
        Button folder=actionButton("ÖPPNA FILMAPP",panel2);box.addView(folder,full(dp(50)));folder.setOnClickListener(v->openFolder());return box;
    }

    private View buildSettingsPage(){
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setClipToPadding(false);
        LinearLayout box=new LinearLayout(this);box.setOrientation(LinearLayout.VERTICAL);box.setPadding(0,dp(8),0,dp(16));
        scroll.addView(box,new ScrollView.LayoutParams(-1,-2));
        LinearLayout model=card();model.addView(label("Transkriberingsläge",16,white));model.addView(label("Base full ger bättre ordprecision; base q5 är snabbare för heldagsrealtid.",12,muted));
        modelMode=new Spinner(this);
        String[] modelLabels={"Högsta kvalitet • small (fördröjd)","Kvalitet • base full (realtid-ish)","Balanserad • base q5 (realtid-ish)","Snabb realtid • tiny q8"};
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
        // Base-q5 is the practical all-day default on older phones: it keeps
        // close to realtime while small/base-full remain available manually.
        int savedMode=getSharedPreferences("settings",MODE_PRIVATE).getInt("model_choice",2);
        modelMode.setSelection(Math.max(0,Math.min(3,savedMode)));
        modelMode.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){
            public void onNothingSelected(android.widget.AdapterView<?> p){}
            public void onItemSelected(android.widget.AdapterView<?> p,View v,int position,long id){
                getSharedPreferences("settings",MODE_PRIVATE).edit().putInt("model_choice",position).apply();
            }
        });
        model.addView(modelMode);box.addView(model,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout lang=card();lang.addView(label("Språk",16,white));lang.addView(label("Automatisk blandning av svenska och English.",13,muted));TextView chosen=label("SV + EN  •  AUTO",14,Color.rgb(93,190,164));chosen.setPadding(dp(4),dp(12),dp(4),0);lang.addView(chosen);box.addView(lang,new LinearLayout.LayoutParams(-1,-2));
        Button battery=actionButton("BATTERIOPTIMERING",panel2);box.addView(battery,full(dp(52)));battery.setOnClickListener(v->batterySettings());
        Button test=actionButton("TESTA MIKROFON MED TTS",panel2);box.addView(test,full(dp(52)));test.setOnClickListener(v->speakDiagnostic());
        TextView privacy=label("PRIVAT LOKALT\nWhisper körs på telefonen. Text sparas som SRT + JSON i Documents/Transcribe, läsbart över USB. Inga ljudfiler sparas.\n\nFörslag: håll telefonen ansluten till USB-ström vid heldagsbruk.",13,muted);privacy.setPadding(dp(8),dp(18),dp(8),dp(8));box.addView(privacy);return scroll;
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
        p.setOnMenuItemClickListener(item->{String s=item.getTitle().toString();if(s.startsWith("Starta")){showPage(0);startCapture();}else if(s.startsWith("Visa"))showPage(1);else if(s.startsWith("Inställ"))showPage(2);else if(s.startsWith("Batteri"))batterySettings();else new AlertDialog.Builder(this).setTitle("Transcribe").setMessage("Offline svensk + engelsk transkribering\n\nSRT sparas lokalt. Inga ljudfiler skickas någonstans.").setPositiveButton("OK",null).show();return true;});p.show();
    }

    private void startCapture(){
        if(ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){ActivityCompat.requestPermissions(this,new String[]{Manifest.permission.RECORD_AUDIO},42);return;}
        Intent i=new Intent(this,TranscriptionService.class);i.putExtra("locale","auto");int choice=modelMode.getSelectedItemPosition();getSharedPreferences("settings",MODE_PRIVATE).edit().putInt("model_choice",choice).putBoolean("capture_running",true).apply();i.putExtra("model_mode",choice==0?"small":choice==1?"quality_full":choice==2?"quality":"realtime");ContextCompat.startForegroundService(this,i);setCaptureUi(true);status.setText(choice==0?"Startar small kvalitetsmodell…":choice==1?"Startar base full…":choice==2?"Startar base q5…":"Startar snabb realtid…");sessionHint.setText("Session pågår • skärmen kan släckas • ljud sparas inte");showPage(0);
    }

    private void batterySettings(){
        // OxygenOS 12 does not reliably resolve the package-specific request
        // intent; the general list is stable and lets the user choose Transcribe.
        try{startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));}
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

    private void refreshHistory(){if(history==null)return;File d=getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS);StringBuilder s=new StringBuilder();if(d!=null&&d.exists()){File[] fs=d.listFiles((x,n)->n.endsWith(".srt"));if(fs!=null){Arrays.sort(fs,(a,b)->Long.compare(b.lastModified(),a.lastModified()));for(File f:fs)s.append("▸  ").append(f.getName()).append("    ").append(Math.max(1,f.length()/1024)).append(" KB\n");}}history.setText(s.length()==0?"Inga sessioner ännu\n\nStarta en session så visas SRT-filerna här.":s.toString());}

    @Override protected void onDestroy(){if(updates!=null)unregisterReceiver(updates);if(tts!=null)tts.shutdown();super.onDestroy();}
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g);if(r==42&&g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED)startCapture();}
}
