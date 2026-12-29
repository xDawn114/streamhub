using System.IO;
using System.Reflection;
using System.Text.Json;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using StreamHub.Host;
using StreamHub.Host.Runtime;

internal static class Program
{
 [STAThread] static void Main(string[] args)
 {
  var root=Path.GetFullPath(args[0]);bool filesLayoutOnly=args.Contains("--files-layout-only");
  var allowed = Path.GetFullPath(Path.Combine(Path.GetTempPath(), "inpalm-host-tests")).TrimEnd(Path.DirectorySeparatorChar) + Path.DirectorySeparatorChar;
  if(!System.Text.RegularExpressions.Regex.IsMatch(root,"^" + System.Text.RegularExpressions.Regex.Escape(allowed) + @"stage\d+-tests[\\/]desktop[\\/]",System.Text.RegularExpressions.RegexOptions.IgnoreCase) || root.Replace('/', '\\').Contains("\\product-source", StringComparison.OrdinalIgnoreCase))throw new IOException("Isolated fixture directory required");
  if (Directory.Exists(root)) throw new IOException("Choose a fresh fixture directory.");
  Directory.CreateDirectory(root);
  var app=new Application {ShutdownMode=ShutdownMode.OnExplicitShutdown};
  var checks=new List<string>();var calls=new List<RuntimeRequest>();var now=DateTimeOffset.UtcNow;
  var devices=new ControlDeviceList(false,[
   new("first-123456","client-one","很长的平板名称 TAB001 平板平板平板",ControlScope.All,false,now,null,"tablet",now),
   new("second-234567","client-two","手机",ControlScope.Remote,false,now,null,"phone",now),
   new("third-345678","client-three","无权限设备",ControlScope.None,false,now),
   new("old-456789","client-old","已撤销设备",ControlScope.All,true,now)]);
  bool filesAvailable=true;
  var files=new TransferSnapshot(new(false,root),[new("client-one","平板",new string('A',64),false)],[]);
  var receivers=new ReceiverSnapshot([],null);
  var engine=new EngineStatus("remote",true,true,null,48989,true,"已就绪");
  var status=new RuntimeStatus("fixture","隔离电脑",engine,engine with{Profile="tablet",Streaming=false},new(false,false,null,"未启用"),"source-only",root,now);
  var runtime=new RuntimeClient((r,_)=>{
   calls.Add(r);
   if(r.Command=="files-status"&&!filesAvailable)return Task.FromResult(new RuntimeResponse(false,"隔离文件接口已断开"));
   if(r.Command=="files-cancel")files=files with{Items=files.Items.Select(x=>x.Id==r.RequestId?x with{State="cancelled"}:x).ToArray()};
   string? payload=r.Command switch {
    "files-status"=>JsonSerializer.Serialize(files,RuntimeProtocol.JsonOptions),
    "control-device-list"=>JsonSerializer.Serialize(devices,RuntimeProtocol.JsonOptions),
    "receiver-list"=>JsonSerializer.Serialize(receivers,RuntimeProtocol.JsonOptions),
    "network-config"=>"{\"provider\":\"lan\",\"serverUrl\":\"\",\"manualAddresses\":\"\"}",
    "host-policy-status"=>JsonSerializer.Serialize(new HostPolicySnapshot(),RuntimeProtocol.JsonOptions),
    "binding-status"=>JsonSerializer.Serialize(new LocalBindingSnapshot(null,null,null),RuntimeProtocol.JsonOptions),_=>null};
   return Task.FromResult(new RuntimeResponse(true,"隔离状态",status,payload));
  });
  var w=new MainWindow(runtime,Path.Combine(root,"preferences.json")){Left=-20000,Top=-20000,ShowInTaskbar=false,ShowActivated=false,Width=940,Height=660};
  T N<T>(string name)where T:class=>(T)w.FindName(name);
  void Invoke(string name,object? sender=null){var method=typeof(MainWindow).GetMethod(name,BindingFlags.Instance|BindingFlags.NonPublic)!;method.Invoke(w,method.GetParameters().Length==0?null:[sender??w,new RoutedEventArgs()]);}
  void RefreshFiles(){typeof(MainWindow).GetMethod("RefreshFilesAsync",BindingFlags.Instance|BindingFlags.NonPublic)!.Invoke(w,null);Pump();}
  void RefreshReceivers(){typeof(MainWindow).GetMethod("RefreshReceiversAsync",BindingFlags.Instance|BindingFlags.NonPublic)!.Invoke(w,null);Pump();}
  void RefreshStatus(){Invoke("RefreshButton_Click");Pump();}
  void Check(bool condition,string label){if(!condition)throw new Exception(label);checks.Add(label);}
  object P(object row,string name)=>row.GetType().GetProperty(name)!.GetValue(row)!;
  object Row(string id)=>N<ItemsControl>("BoundDevicesList").Items.Cast<object>().Single(x=>(string)P(x,"Id")==id);
  w.Loaded+=(_,_)=>w.Dispatcher.BeginInvoke(DispatcherPriority.ApplicationIdle,new Action(()=>{
   try {
    Pump();N<TabControl>("Pages").SelectedItem=N<TabItem>("FilesPage");Pump();
    Check(N<TabItem>("FilesPage").Content is Grid,"files use bounded grid, not nested page scrollers");
    var sendButton = N<Button>("SendFileButton");
    var fileState = N<TextBlock>("FileInlineStateText");
    Check(!sendButton.IsEnabled && fileState.IsVisible && fileState.Text.Contains("文件传输未开启") &&
        !N<TextBlock>("SharedFoldersText").IsVisible, "disabled send shows one reason rather than duplicate folder status");
    Check(sendButton.ToolTip is null || !ToolTipService.GetIsEnabled(sendButton), "sending does not duplicate the inline reason on hover");
    Check(N<StackPanel>("FileTasksEmptyState").IsVisible,"empty tasks occupy the task area");
    files=files with{Settings=files.Settings with{Enabled=true}};RefreshFiles();
    Check(N<Button>("FileInlineAllowButton").IsVisible&&!N<Button>("SendFileButton").IsEnabled,"pending authorization has a local verification action");
    files=files with{Devices=[files.Devices[0] with{Allowed=true}]};RefreshFiles();
    Check(sendButton.IsEnabled && !fileState.IsVisible && N<TextBlock>("SharedFoldersText").IsVisible && N<StackPanel>("FileTasksEmptyState").IsVisible,
        "grant immediately enables the toolbar action and clears the inline reason without hiding the empty state");
    files=files with{Devices=[files.Devices[0] with{UsesDevicePermissions=true}]};RefreshFiles();
    Invoke("GrantFiles_Click",new Button{Tag="allow"});Pump();
    Check(calls.Any(r=>r.Command=="control-device-scope"&&r.RequestId=="first-123456"&&r.DeviceScope==(int)ControlScope.All)&&!calls.Any(r=>r.Command=="files-grant"),"bound file action uses the existing central permission without another grant");
    filesAvailable = false;
    RefreshFiles();
    Check(!sendButton.IsEnabled && fileState.IsVisible && fileState.Text == "文件状态暂不可用", "failed file status invalidates a previous grant snapshot");
    filesAvailable = true;
    RefreshFiles();
    files=files with{Items=[new("receiving","client-one","upload","正在接收的很长文件名 中文 emoji.txt",1024,"",512),new("complete","client-one","download","完成.zip",0,"",State:"completed"),new("cancelled","client-one","upload","取消.bin",long.MaxValue,"",long.MaxValue,State:"cancelled")]};RefreshFiles();
    var list=N<ListBox>("FileTaskList");Check(list.Items.Count==3&&!N<StackPanel>("FileTasksEmptyState").IsVisible,"three task states replace empty overlay");
    var first=list.Items[0];Check((int)P(first,"Percent")==50&&(string)P(first,"Direction")=="电脑接收"&&(string)P(first,"Size")=="1 KiB"&&(bool)P(first,"CanCancel"),"task fields show receiving progress, size and direction");
    Check((int)P(list.Items[1],"Percent")==100&&!(bool)P(list.Items[1],"CanCancel")&&(int)P(list.Items[2],"Percent")==100,"zero-size completion and huge sizes avoid overflow");
    foreach(string id in new[]{"complete","cancelled"}){list.SelectedValue=id;int before=calls.Count(x=>x.Command=="files-cancel");Invoke("CancelFile_Click");Pump();Check(!N<Button>("CancelFileButton").IsEnabled&&calls.Count(x=>x.Command=="files-cancel")==before,"ended task cannot be cancelled: "+id);}
    list.SelectedValue="receiving";Check(N<Button>("CancelFileButton").IsEnabled,"active task can be selected for cancellation");Invoke("CancelFile_Click");Pump();
    Check(calls.Count(x=>x.Command=="files-cancel")==1&&calls.Single(x=>x.Command=="files-cancel").RequestId=="receiving","cancel identifies only the selected active task");
    // Rendering at these DPIs is an offline pixel check, not a change to OS display scaling.
    foreach(int theme in new[]{1,2})foreach(int width in new[]{940,1280})foreach(double dpi in new[]{120d,144d}){
     N<ComboBox>("ThemeChoice").SelectedIndex=theme;w.Width=width;w.Height=width==940?660:760;w.UpdateLayout();Pump();
     var send=N<Button>("SendFileButton");var box=N<ComboBox>("FileDeviceBox");
     Check(box.ActualWidth>=220&&box.TranslatePoint(new Point(box.ActualWidth,0),send).X<=0,$"toolbar separated theme {theme}, width {width}, dpi {dpi}");
     Check(Math.Abs(box.ActualWidth-280)<1,"file selector stays at 280 device-independent pixels");
     var directory=N<TextBlock>("FileDirectoryText");var open=N<Button>("FileOpenDirectoryButton");var gap=directory.TranslatePoint(new Point(directory.ActualWidth,0),open).X;
     Save((FrameworkElement)w.Content,Path.Combine(root,$"files-{theme}-{width}-{dpi}.png"),dpi);
     Check(gap>=-9&&gap<=0,$"receive directory and open action form one tight group (gap={gap}, directory={directory.ActualWidth}, open={open.ActualWidth})");
     Check(directory.Text==root&&directory.TextWrapping==TextWrapping.Wrap&&directory.TextTrimming==TextTrimming.None,"receive directory preserves the full path and wraps instead of clipping");
     Check(list.ActualHeight>250&&Descendants(list).OfType<ScrollViewer>().First().ViewportHeight>0,"task list stretches and scrolls internally");
     foreach(var button in new[]{N<Button>("FileOpenDirectoryButton"),send}){var pos=button.TranslatePoint(new Point(),(UIElement)N<TabItem>("FilesPage").Content);Check(pos.X>=0&&pos.X+button.ActualWidth<=((FrameworkElement)N<TabItem>("FilesPage").Content).ActualWidth+1,"toolbar actions inside minimum viewport");}
     Save((FrameworkElement)w.Content,Path.Combine(root,$"files-{theme}-{width}-{dpi}.png"),dpi);
    }
    w.Width=940;w.Height=660;N<TabControl>("Pages").SelectedItem=N<TabItem>("HomePage");RefreshStatus();
    Check(!(bool)P(Row("first-123456"),"Online")&&!(bool)P(Row("second-234567"),"Online"),"recent contact alone does not imply online");
    w.UpdateLayout();Pump();
    var name=Descendants(N<ItemsControl>("BoundDevicesList")).OfType<TextBlock>().First(t=>t.Text==devices.Devices[0].Name);
    var type=Descendants((DependencyObject)name.Parent).OfType<TextBlock>().Single(t=>t.Text=="平板");
    var chipGap=name.TranslatePoint(new Point(name.ActualWidth,0),type).X;
    Check(chipGap>=-17&&chipGap<=-7,"device type follows its name instead of the right-hand actions");
    if(filesLayoutOnly){Save((FrameworkElement)w.Content,Path.Combine(root,"devices-minimum.png"),144);File.WriteAllText(Path.Combine(root,"result.json"),JsonSerializer.Serialize(new{passed=true,count=checks.Count,checks,installedServiceCalls=0,operatingSystemInputSent=false},new JsonSerializerOptions{WriteIndented=true}));return;}
    receivers=new([new("client-one","平板",2560,1600,60,[0,90],now.AddSeconds(-31))],null);RefreshReceivers();Invoke("RenderUnifiedDevices");
    Check(!(bool)P(Row("first-123456"),"Online"),"expired receiver is not online");
    receivers=new([receivers.Receivers[0] with{LastSeen=DateTimeOffset.UtcNow}],null);RefreshReceivers();Invoke("RenderUnifiedDevices");
    Check((bool)P(Row("first-123456"),"Online"),"fresh receiver is online");
    receivers=new([],null);RefreshReceivers();status=status with{Remote=engine with{Streaming=true},Controller=new("second-234567","手机","fixture",true)};RefreshStatus();
    Check((bool)P(Row("second-234567"),"Online")&&!(bool)P(Row("first-123456"),"Online"),"active authenticated session marks only its own device");
    var menuButton=Descendants(N<ItemsControl>("BoundDevicesList")).OfType<Button>().First(b=>b.Tag as string=="first-123456"&&b.ContextMenu is not null);
    Invoke("OpenDeviceMenu_Click",menuButton);Pump();var menu=menuButton.ContextMenu!;
     MenuItem MenuAction(string label) => menu.Items.OfType<MenuItem>().Single(item => (string)item.Header == label);
     MenuAction("设备详情").RaiseEvent(new RoutedEventArgs(MenuItem.ClickEvent));Pump();
     Check(N<TextBlock>("BoundDeviceDetailText").Text.Contains("ID first-123456"),"identity lives in device details");N<Popup>("BoundDeviceDetailsPopover").IsOpen=false;
     var rename=MenuAction("备注名称");Check(rename.Tag as string=="first-123456","device context menu binds to its placement target identity");
    menu.IsOpen=false;rename.RaiseEvent(new RoutedEventArgs(MenuItem.ClickEvent));Check(N<Grid>("AliasDialog").IsVisible,"rename accepts menu item credential id");Invoke("CloseDeviceAlias_Click");
     MenuAction("设备权限").RaiseEvent(new RoutedEventArgs(MenuItem.ClickEvent));Pump();
     var permissionDevices = N<ComboBox>("ControlDeviceBox");
     Check((string)permissionDevices.SelectedValue=="first-123456","permissions menu selects the correct identity");
     void CheckScopes(string id, bool remote, bool tablet, bool filesAllowed) {
      permissionDevices.SelectedValue = id;
      Pump();
      Check(N<CheckBox>("ControlRemoteCheck").IsChecked == remote && N<CheckBox>("ControlTabletCheck").IsChecked == tablet &&
       N<CheckBox>("ControlFilesCheck").IsChecked == filesAllowed, "permission checkboxes reflect scopes for " + id);
     }
     CheckScopes("first-123456", true, true, true);
     CheckScopes("second-234567", true, false, false);
     CheckScopes("third-345678", false, false, false);
     Invoke("CloseDevicePermissions_Click");Pump();
    w.UpdateLayout();Pump();Save((FrameworkElement)w.Content,Path.Combine(root,"devices-minimum.png"),144);
    Invoke("OpenHelp_Click");Pump();var close=N<Button>("HelpCloseButton");
    Check(close.Width==32&&close.Height==32&&AutomationProperties.GetName(close)=="关闭使用手册","manual icon has a small target and readable name");
    var help = N<Grid>("HelpDialog");
    void CheckHelpExit(string action) {
     Check(!help.IsHitTestVisible, action + " releases pointer input immediately");
     var deadline = System.Diagnostics.Stopwatch.StartNew();
     while (help.IsVisible && deadline.ElapsedMilliseconds < 1000) Pump();
     Check(!help.IsVisible, action + " finishes the closing animation");
    }
    close.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
    CheckHelpExit("Manual close button");
    Invoke("OpenHelp_Click");
    help.RaiseEvent(new KeyEventArgs(Keyboard.PrimaryDevice,PresentationSource.FromVisual(w),0,Key.Escape){RoutedEvent=Keyboard.PreviewKeyDownEvent});
    CheckHelpExit("Manual Escape");
    // Test routed input on the fixture only; no SendInput, ADB or installed runtime.
    w.Activate();var home=N<RadioButton>("HomeNavigation");home.Focus();Pump();
    Check(home.IsKeyboardFocused,"fixture can focus the actual navigation control");
    home.RaiseEvent(new KeyEventArgs(Keyboard.PrimaryDevice,PresentationSource.FromVisual(w),0,Key.Tab){RoutedEvent=Keyboard.PreviewKeyDownEvent});
    home.ApplyTemplate();var frame=(Border)home.Template.FindName("Frame",home);Pump();
    var selectedFocus=(Border)home.Template.FindName("SelectedFocus",home);
    Check(FocusInput.GetKeyboardMode(home)&&selectedFocus.IsVisible&&frame.BorderBrush==w.FindResource("Accent"),"keyboard Tab paints focus ring");
    home.RaiseEvent(new MouseButtonEventArgs(Mouse.PrimaryDevice,0,MouseButton.Left){RoutedEvent=Mouse.PreviewMouseDownEvent});Pump();
    Check(!FocusInput.GetKeyboardMode(home)&&!selectedFocus.IsVisible&&frame.BorderBrush is SolidColorBrush { Color.A: 0 } &&
        frame.Background==w.FindResource("NavigationSelected")&&home.FocusVisualStyle is null,"pointer leaves flat selection without either focus ring");
    void FocusRing(Control control,string target){
     control.Focus();Pump();Check(control.IsKeyboardFocused,"keyboard focus reaches "+control.GetType().Name);
     control.RaiseEvent(new KeyEventArgs(Keyboard.PrimaryDevice,PresentationSource.FromVisual(w),0,Key.Tab){RoutedEvent=Keyboard.PreviewKeyDownEvent});Pump();
     control.ApplyTemplate();var ink=(Border)control.Template.FindName(target,control);
     Check(ink.IsVisible && ink.BorderBrush==w.FindResource(control is TabItem ? "Focus" : "Accent"),"Tab focus is visible on "+control.GetType().Name);
     control.RaiseEvent(new MouseButtonEventArgs(Mouse.PrimaryDevice,0,MouseButton.Left){RoutedEvent=Mouse.PreviewMouseDownEvent});Pump();
     Check(!FocusInput.GetKeyboardMode(control)&&control.FocusVisualStyle is null&&(control is not TabItem||!ink.IsVisible),"pointer removes keyboard ring and decorator from "+control.GetType().Name);
    }
    FocusRing(N<Button>("HeaderMenuButton"),"Frame");FocusRing(N<RadioButton>("SettingsNavigation"),"Frame");
    N<TabControl>("Pages").SelectedItem=N<TabItem>("SettingsPage");Pump();
    foreach(TabItem tab in N<TabControl>("SettingsCategories").Items)FocusRing(tab,"FocusRing");
    N<TabControl>("SettingsCategories").SelectedItem=N<TabItem>("AppearanceSettingsCategory");Pump();FocusRing(N<ComboBox>("ThemeChoice"),"InputFrame");
    // Enter raises the manual close command; Escape and focus return remain intact.
    Invoke("OpenHelp_Click");Pump();N<Button>("HelpCloseButton").RaiseEvent(new RoutedEventArgs(Button.ClickEvent));Pump();Check(N<Button>("HeaderMenuButton").IsKeyboardFocused,"manual close returns keyboard focus to the header");
    var permissionWrites = calls.Where(r => r.Command is "files-permissions" or "control-device-scope" or "network-provider").ToArray();
    Check(permissionWrites.Length == 1 && permissionWrites[0].Command == "control-device-scope" &&
     permissionWrites[0].RequestId == "first-123456" && permissionWrites[0].DeviceScope == (int)ControlScope.All,
     "only the explicit grant changes permissions and view rendering does not write settings");
    File.WriteAllText(Path.Combine(root,"result.json"),JsonSerializer.Serialize(new{passed=true,count=checks.Count,checks,installedServiceCalls=0,operatingSystemInputSent=false,dpiMethod="RenderTargetBitmap 120/144 DPI; OS scaling unchanged"},new JsonSerializerOptions{WriteIndented=true}));
   }catch(Exception error){Environment.ExitCode=1;File.WriteAllText(Path.Combine(root,"result.json"),JsonSerializer.Serialize(new{passed=false,error=error.ToString(),checks}));}
   finally{w.DisposeWindow();w.Close();app.Shutdown();}
  }));w.Show();app.Run();
 }
 static void Pump(int ms=65){var frame=new DispatcherFrame();var timer=new DispatcherTimer{Interval=TimeSpan.FromMilliseconds(ms)};timer.Tick+=(_,_)=>{timer.Stop();frame.Continue=false;};timer.Start();Dispatcher.PushFrame(frame);}
 static IEnumerable<DependencyObject> Descendants(DependencyObject root){for(int i=0;i<VisualTreeHelper.GetChildrenCount(root);i++){var child=VisualTreeHelper.GetChild(root,i);yield return child;foreach(var nested in Descendants(child))yield return nested;}}
 static void Save(FrameworkElement element,string path,double dpi){element.UpdateLayout();double scale=dpi/96;var image=new RenderTargetBitmap((int)Math.Ceiling(element.ActualWidth*scale),(int)Math.Ceiling(element.ActualHeight*scale),dpi,dpi,PixelFormats.Pbgra32);image.Render(element);var png=new PngBitmapEncoder();png.Frames.Add(BitmapFrame.Create(image));using var file=File.Create(path);png.Save(file);}
}
