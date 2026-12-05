### Installation

Install the Yue client globally so the `yue` command is on your PATH:

```bash
pip install -e .
```

Install `client-main.py` as the global `yue` command (from the directory containing `client-main.py`; ensure `~/.local/bin` is on your PATH):

```bash
ln -sf "$(pwd)/client-main.py" ~/.local/bin/yue
chmod +x ~/.local/bin/yue
```

### WebView Debugger

In the Activity, enable debugging on the `WebView`.

```java
WebView view = findViewById(R.id.webView1);
view.setWebContentsDebuggingEnabled(true);
```

In chrome browse the the following URL:

```
chrome://inspect/#devices
```

Then click `inspect` on the Remote Target.