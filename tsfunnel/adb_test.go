package main

import (
	"strings"
	"testing"
)

// adb.* rides with the phone target, reaches the phone as adb_* actions,
// and its failures are catchable with a receiver-qualified failed_call.
func TestAdbScriptSteps(t *testing.T) {
	app, bridge := newScriptApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "adb_shell":
			return map[string]any{"outcome": outcomeSent, "output": "model", "exit_code": float64(0), "truncated": false}
		case "adb_status":
			return map[string]any{"state": "ready", "enabled": true, "connected": true}
		case "adb_unlock":
			return map[string]any{"outcome": outcomeSent, "error_code": "unlock_failed", "error": "still locked"}
		case "adb_tap", "adb_type", "adb_key", "adb_swipe", "adb_input":
			return map[string]any{"outcome": outcomeSent}
		case "adb_ime_type":
			return map[string]any{"outcome": outcomeSent, "length": float64(2), "ime_restored": true}
		}
		return nil
	})
	out := checkedRun(t, app, fullCaller, "phone", "", `
		const sh = adb.shell("getprop ro.product.model");
		const st = adb.status();
		adb.tap({x: 10, y: 20});
		adb.type("Hi");
		const ime = adb.imeType("你好");
		adb.key("back");
		adb.swipe({x1: 1, y1: 2, x2: 3, y2: 4});
		adb.input("keyevent 66");
		let caught = "";
		try { adb.unlock(); } catch (e: any) { caught = e.code; }
		return {output: sh.output, state: st.state, caught, imeLength: ime.length, imeRestored: ime.ime_restored};
	`)
	if out["ok"] != true {
		t.Fatalf("adb script failed: %v", out)
	}
	result := out["result"].(map[string]any)
	if result["output"] != "model" || result["state"] != "ready" || result["caught"] != "unlock_failed" || result["imeLength"] != float64(2) || result["imeRestored"] != true {
		t.Fatalf("adb script result = %v", result)
	}
	want := []string{"adb_shell", "adb_status", "adb_tap", "adb_type", "adb_ime_type", "adb_key", "adb_swipe", "adb_input", "adb_unlock"}
	got := bridge.list()
	if len(got) != len(want) {
		t.Fatalf("bridge actions = %v, want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("bridge actions = %v, want %v", got, want)
		}
	}
	if bridge.params[0]["command"] != "getprop ro.product.model" {
		t.Fatalf("adb_shell params = %v", bridge.params[0])
	}
}

// An uncaught unlock failure names adb.unlock, not a bare unlock, and the
// script can still report it instead of dying on device_locked.
func TestAdbUnlockFailureNamesReceiver(t *testing.T) {
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "adb_unlock" {
			return map[string]any{"outcome": outcomeSent, "error_code": "unlock_failed", "error": "still locked"}
		}
		return nil
	})
	out := checkedRun(t, app, fullCaller, "phone", "", `return adb.unlock()`)
	if out["ok"] != false || out["error_code"] != "unlock_failed" || out["failed_call"] != "adb.unlock" {
		t.Fatalf("unlock failure = %v", out)
	}
}

// adb is not part of a browser-only run, at typecheck time.
func TestAdbAbsentFromBrowserTarget(t *testing.T) {
	app, bridge := newScriptApp(t, nil)
	out := checkedRun(t, app, fullCaller, "browser", "", `return adb.status()`)
	if out["error_code"] != "type_error" || len(bridge.list()) != 0 {
		t.Fatalf("browser adb = %v calls=%v", out, bridge.list())
	}
}

func TestAdbBudgetsAndLease(t *testing.T) {
	if phoneBudgetFor("adb_shell") != longPhoneBudgetMs || phoneBudgetFor("adb_unlock") != longPhoneBudgetMs || phoneBudgetFor("adb_ime_type") != longPhoneBudgetMs {
		t.Fatal("adb_shell, adb_unlock and adb_ime_type need the long budget")
	}
	app := &App{backgroundReplies: true}
	if app.needsPhoneScreen("adb_status") {
		t.Fatal("adb_status must not take the screen lease")
	}
	for _, action := range []string{"adb_shell", "adb_unlock", "adb_input", "adb_type", "adb_ime_type", "adb_key", "adb_tap", "adb_swipe"} {
		if !app.needsPhoneScreen(action) {
			t.Fatalf("%s must take the screen lease", action)
		}
		if !knownRPCActions[action] {
			t.Fatalf("%s missing from knownRPCActions", action)
		}
	}
	for _, code := range []string{"adb_disabled", "adb_unavailable", "adb_unauthorized", "adb_timeout", "adb_failed", "unlock_failed", "adb_cooldown", "ime_not_enabled", "ime_no_input", "ime_failed"} {
		if !activityCodes[code] {
			t.Fatalf("%s missing from activityCodes", code)
		}
		if errorHints[code] == "" {
			t.Fatalf("%s missing an error hint", code)
		}
	}
}

func TestAdbHelpTopics(t *testing.T) {
	if guide := scriptGuide("adb"); !strings.Contains(guide, "adb.shell") || !strings.Contains(guide, "adb.unlock") {
		t.Fatalf("adb guide incomplete: %s", guide)
	}
	if guide := scriptGuide("adb.imeType"); !strings.Contains(guide, "ime_not_enabled") || !strings.Contains(guide, "ime_restored") {
		t.Fatalf("adb.imeType guide incomplete: %s", guide)
	}
	if guide := scriptGuide("adb.unlock"); !strings.Contains(guide, "never takes a PIN") && !strings.Contains(guide, "no PIN argument") {
		t.Fatalf("adb.unlock guide must say it takes no PIN: %s", guide)
	}
	decl := apiDeclarations("phone")
	if !strings.Contains(decl, "interface Adb") || !strings.Contains(decl, "unlock():") {
		t.Fatalf("phone declarations missing Adb: %s", decl)
	}
	if decl := apiDeclarations("browser"); strings.Contains(decl, "interface Adb") {
		t.Fatal("browser declarations must not carry Adb")
	}
}
