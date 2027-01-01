// Linux entry point for the UGOS app. Exec keeps the JVM as the managed PID.
package main

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"syscall"
	"time"
)

func fail(err error) {
	if err != nil {
		fmt.Fprintln(os.Stderr, "XAS:", err)
		os.Exit(1)
	}
}

func directory(name string) string {
	d := os.Getenv(name)
	if !filepath.IsAbs(d) {
		fail(fmt.Errorf("missing absolute %s", name))
	}
	return filepath.Clean(d)
}

var buildTag = "dev"

// Only use C1 on restricted amd64 after exercising the actual bundled JVM.
// A fatal error in this build's C1 process selects the compatible path on restart.
func canRunC1(loader string, base []string, root, logs, crashPrefix string) bool {
	entries, err := os.ReadDir(logs)
	if err == nil {
		for _, file := range entries {
			if strings.HasPrefix(file.Name(), crashPrefix) && strings.HasSuffix(file.Name(), ".log") {
				fmt.Fprintln(os.Stderr, "XAS: earlier C1 crash detected, using interpreter")
				return false
			}
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	probe := append(base[1:len(base):len(base)], "-XX:TieredStopAtLevel=1", "-Xbatch", "-XX:-CreateCoredumpOnCrash",
		"-XX:ErrorFile="+filepath.Join(logs, "hs_err_probe_pid%p.log"), "-cp", filepath.Join(root, "app"), "JitProbe")
	cmd := exec.CommandContext(ctx, loader, probe...)
	cmd.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	out, err := cmd.Output()
	if err != nil || strings.TrimSpace(string(out)) != "C1_OK" {
		fmt.Fprintln(os.Stderr, "XAS: C1 self-test failed or timed out, using interpreter")
		return false
	}
	return true
}

func main() {
	root := directory("UGAPP_INSTALL_DIR")
	data := directory("UGAPP_DATA_DIR")
	cache := directory("UGAPP_CACHE_DIR")
	logs := directory("UGAPP_LOG_DIR")
	port := os.Getenv("UGAPP_PORT_HTTP")
	if port == "" {
		port = os.Getenv("SERVER_PORT")
	}
	if n, err := strconv.Atoi(port); err != nil || n < 1 || n > 65535 {
		fail(fmt.Errorf("UGOS did not assign a valid HTTP port"))
	}
	syscall.Umask(0027)
	fail(os.Chdir(data))
	fail(os.MkdirAll(filepath.Join(data, "db"), 0700))
	tmp := filepath.Join(cache, "tmp")
	fail(os.MkdirAll(tmp, 0700))
	for _, name := range []string{"JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "SERVER_UNIX_SOCKET", "SERVER_CONTEXT_PATH", "SQLITE_URL", "GODEBUG"} {
		fail(os.Unsetenv(name))
	}
	// Java derives the native filename encoding from glibc, even with file.encoding=UTF-8.
	locales := filepath.Join(root, "exif", "runtime", "locale")
	for name, value := range map[string]string{
		"APP_PLATFORM": "ugos", "SERVER_PORT": port,
		"APP_DB_PATH": filepath.Join(data, "db", "xiaomialbumsyncer.db"),
		"HOME":        data, "TMPDIR": tmp,
		"LANG": "C.UTF-8", "LC_ALL": "C.UTF-8", "LOCPATH": locales,
		"PATH": filepath.Join(root, "exif") + ":" + filepath.Join(root, "jre", "bin"),
	} {
		fail(os.Setenv(name, value))
	}
	// The UGOS filesystem view need not include /lib64, the linker cache or system zlib.
	loaderName := map[string]string{"amd64": "ld-linux-x86-64.so.2", "arm64": "ld-linux-aarch64.so.1"}[runtime.GOARCH]
	if loaderName == "" {
		fail(fmt.Errorf("unsupported runtime architecture %s", runtime.GOARCH))
	}
	lib := filepath.Join(root, "exif", "runtime", "lib")
	loader := filepath.Join(lib, loaderName)
	jre := filepath.Join(root, "jre")
	java := filepath.Join(jre, "bin", "java")
	jlib := filepath.Join(jre, "lib")
	jar := filepath.Join(root, "app", "xas.jar")
	for _, path := range []string{loader, java, filepath.Join(jlib, "libjli.so"), filepath.Join(lib, "libz.so.1"),
		filepath.Join(locales, "C.UTF-8", "LC_CTYPE"), jar} {
		_, err := os.Stat(path)
		fail(err)
	}
	for _, env := range os.Environ() {
		key, _, _ := strings.Cut(env, "=")
		if strings.HasPrefix(key, "LD_") {
			fail(os.Unsetenv(key))
		}
	}
	search := strings.Join([]string{jlib, filepath.Join(jlib, "server"), lib}, ":")
	args := []string{loader, "--inhibit-cache", "--library-path", search, java,
		"-Xms32m", "-Xmx512m", "-XX:+UseG1GC", "-XX:-UsePerfData", "-XX:ActiveProcessorCount=4",
		"-Djava.awt.headless=true", "-Djava.io.tmpdir=" + tmp, "-Dorg.sqlite.tmpdir=" + tmp,
		"-Duser.home=" + data, "-Djava.net.preferIPv4Stack=true", "-Dfile.encoding=UTF-8",
		"--enable-native-access=ALL-UNNAMED"}
	// jspawnhelper uses the system ELF interpreter. Fork can exec the static ExifTool entry directly.
	args = append(args, "-Djdk.lang.Process.launchMechanism=FORK")
	_, procErr := os.Stat("/proc/self/exe")
	_, cpuErr := os.Stat("/proc/cpuinfo")
	mode, crashPrefix := "mixed", "hs_err_pid"
	if procErr != nil || cpuErr != nil {
		args = append(args, "-XX:-UseContainerSupport")
		if runtime.GOARCH == "amd64" {
			args = append(args, "-XX:UseAVX=0", "-XX:UseSSE=2")
			c1Prefix := "hs_err_c1_" + buildTag + "_pid"
			if canRunC1(loader, args, root, logs, c1Prefix) {
				mode, crashPrefix = "c1", c1Prefix
				args = append(args, "-XX:TieredStopAtLevel=1")
			} else {
				mode = "interpreted"
				args = append(args, "-Xint")
			}
		}
	}
	args = append(args, "-XX:ErrorFile="+filepath.Join(logs, crashPrefix+"%p.log"),
		"-Dxas.jvm.mode="+mode, "-Dxas.ugos.proc="+strconv.FormatBool(procErr == nil),
		"-Dxas.ugos.cpuinfo="+strconv.FormatBool(cpuErr == nil))
	fmt.Fprintf(os.Stderr, "XAS: launching bundled JVM arch=%s proc=%t cpuinfo=%t mode=%s\n", runtime.GOARCH, procErr == nil, cpuErr == nil, mode)
	args = append(args, "-jar", jar, "--server.host=127.0.0.1", "--server.port="+port)
	if err := syscall.Exec(loader, args, os.Environ()); err != nil {
		fail(fmt.Errorf("exec bundled loader %s: %w", loaderName, err))
	}
}
