/*
 * Offline regression tests: executes the actual app script with a mocked Hubitat boundary.
 * Run from the repository root (optional argument selects a historical source file):
 * /opt/homebrew/opt/openjdk@17/bin/java -cp '/Users/home/.local/share/opencode/bin/kotlin-ls/lib/groovy-3.0.25.jar:/Users/home/.local/share/opencode/bin/kotlin-ls/lib/groovy-json-3.0.25.jar' groovy.ui.GroovyMain tests/GlucoseAnnouncerRegression.groovy [GlucoseAnnouncer.groovy]
 * No network, hub, wall-clock sleeps, or external test dependencies are used.
 */

class Speaker {
    String id
    String displayName
    Map values = [volume: 25, connectionStatus: 'online', playbackStatus: 'idle', mediaDuration: 20]
    List plays = []
    List restores = []
    Closure clock

    Object currentValue(String name) { values[name] }
    boolean hasCommand(String name) { name in ['playTrack', 'initialize'] }
    String getDataValue(String name) { null }
    void initialize() { /* Driver reconnect is completed explicitly by each scenario. */ }
    void playTrack(String url, Integer volume = null) {
        plays << [at: clock(), url: url, volume: volume]
        if (volume != null) values.volume = volume
    }
    void setVolume(Integer volume) {
        restores << [at: clock(), volume: volume]
        values.volume = volume
    }
}

class Hub {
    long time = 1_000_000L
    final long start = time
    Map state = [:]
    Map settings
    Map<String, Map> jobs = [:]
    List requests = []
    Script app

    Hub(File source, int count = 1) {
        def speakers = (1..count).collect { n ->
            new Speaker(id: "${n}", displayName: "Speaker ${n}", clock: { time })
        }
        settings = [speakers: speakers, announceVolume: 70, restoreVolume: true,
                    endpointUrl: 'https://endpoint.invalid/audio', autoOffSecs: 0, logEnable: false]
        def quietLog = new Expando(info: { Object ignored -> }, warn: { Object ignored -> },
                                   error: { Object ignored -> }, debug: { Object ignored -> })
        Binding binding = new Binding([
            state: state, settings: settings, log: quietLog, location: [timeZone: TimeZone.getTimeZone('UTC')],
            definition: { Map ignored -> }, preferences: { Closure ignored -> }, mappings: { Closure ignored -> },
            now: { time }, getChildDevice: { String ignored -> null }, app: [id: 'test'],
            asynchttpGet: { String callback, Map options, Object data ->
                requests << [callback: callback, options: options, data: data]
            },
            runIn: { Number seconds, String method, Map options ->
                jobs[method] = [at: time + seconds.longValue() * 1000, method: method]
            },
            unschedule: { String method -> jobs.remove(method) }
        ])
        app = new GroovyShell(binding).parse(source)
        app.run()
    }

    Object call(String method, Object... args) {
        def target = app.class.declaredMethods.find { it.name == method && it.parameterCount == args.length }
        assert target != null: "App method not found: ${method}/${args.length}"
        target.accessible = true
        try { target.invoke(app, args) }
        catch (java.lang.reflect.InvocationTargetException e) { throw e.cause }
    }

    void advance(int seconds) {
        long end = start + seconds * 1000L
        assert end >= time
        int steps = 0
        while (jobs.values().any { it.at <= end }) {
            assert ++steps < 1000: 'Scheduler did not settle'
            Map next = jobs.values().findAll { it.at <= end }.min { it.at }
            time = next.at
            jobs.remove(next.method)
            call(next.method as String)
        }
        time = end
    }

    void play() { call('playOnSpeakers', 'https://audio.invalid/clip.mp3', [:]) }
    void respond() {
        call('levelsResponse', new Expando(getStatus: { 200 },
             getData: { [url: 'https://audio.invalid/clip.mp3'] }), [:])
    }
    Speaker speaker(int index = 0) { settings.speakers[index] }
    void offline(int index = 0) { speaker(index).values.connectionStatus = 'offline' }
    void online(int index = 0) { speaker(index).values.connectionStatus = 'online' }
}

// Hubitat supplies Date.format via Groovy's date extension; the standalone core jars do not.
Date.metaClass.format = { String pattern, TimeZone zone ->
    def formatter = new java.text.SimpleDateFormat(pattern)
    formatter.timeZone = zone
    formatter.format(delegate)
}

File source = new File(args ? args[0] : 'GlucoseAnnouncer.groovy')
assert source.isFile(): "Missing source: ${source}"
Map<String, Closure> cases = [:]

cases['real press during dry asynchronous fetch cannot enable casting'] = {
    def hub = new Hub(source)
    hub.state.dryRun = true
    hub.call('announce', [:])
    hub.advance(1)
    hub.call('announce', [:])
    assert hub.requests.size() == 1
    assert hub.state.dry == true: 'Rejected real press changed accepted dry request'
    hub.respond()
    assert hub.speaker().plays.empty
    assert hub.state.dry == false
}

cases['rejected dry flag is consumed without changing accepted real request'] = {
    def hub = new Hub(source)
    hub.call('announce', [:])
    hub.advance(1)
    hub.state.dryRun = true
    hub.call('announce', [:])
    assert hub.state.dryRun == false: 'Rejected dry request leaked its one-shot flag'
    assert hub.state.dry == false: 'Rejected dry request changed accepted real request'
    hub.respond()
    assert hub.speaker().plays.size() == 1
    hub.advance(21)
    hub.call('announce', [:])
    assert hub.state.dry == false
    assert hub.requests.size() == 2
}

cases['normal playback restores original volume after clip'] = {
    def hub = new Hub(source)
    hub.play()
    hub.advance(26)
    assert hub.speaker().restores.empty
    hub.advance(27)
    assert hub.speaker().restores == [[at: hub.start + 27000, volume: 25]]
    assert !hub.state.volSnapshot
}

cases['late resend cancels old restore inside four-second planning gap'] = {
    def hub = new Hub(source)
    hub.offline()
    hub.play()
    hub.advance(24)
    assert hub.jobs.restoreVolumes.at == hub.start + 27000
    hub.online()
    hub.advance(25)
    assert hub.speaker().plays.size() == 2
    assert !hub.jobs.restoreVolumes: 'Old restore survived late dispatch'
    hub.advance(28)
    assert hub.speaker().restores.empty: 'Old timer restored volume into the resent clip'
    assert hub.state.volSnapshot == ['1': 25]
    hub.advance(51)
    assert hub.speaker().restores.empty
    hub.advance(52)
    assert hub.speaker().restores*.volume == [25]
}

cases['late resend resets exhausted duration budget and protects repeated probes'] = {
    def hub = new Hub(source)
    hub.speaker().values.mediaDuration = 0
    hub.offline()
    hub.play()
    hub.advance(14)
    assert hub.state.durationProbes == 3
    hub.online()
    hub.advance(15)
    assert hub.state.durationProbes == 0: 'Late dispatch did not reset duration probe budget'
    hub.advance(27)
    assert hub.state.durationProbes == 3
    assert hub.speaker().restores.empty
    assert hub.state.volSnapshot == ['1': 25]
    hub.speaker().values.mediaDuration = 30
    hub.advance(63)
    assert hub.speaker().restores.empty
    hub.advance(64)
    assert hub.speaker().restores*.volume == [25]
}

cases['successive reconnects defer shared restore without resnapshotting volumes'] = {
    def hub = new Hub(source, 2)
    hub.speaker(1).values.volume = 35
    hub.offline(0)
    hub.offline(1)
    hub.play()
    hub.advance(24)
    hub.online(0)
    hub.advance(25)
    hub.advance(49)
    hub.online(1)
    hub.advance(50)
    assert !hub.jobs.restoreVolumes: 'Second reconnect left first reconnect restore armed'
    hub.advance(53)
    assert hub.settings.speakers.every { it.restores.empty }
    assert hub.state.volSnapshot == ['1': 25, '2': 35]
    hub.advance(77)
    assert hub.speaker(0).restores*.volume == [25]
    assert hub.speaker(1).restores*.volume == [35]
}

cases['timeout preserves t115 resend snapshot and job, abandons only offline target'] = {
    def hub = new Hub(source, 2)
    hub.offline(0)
    hub.offline(1)
    hub.play()
    hub.advance(114)
    hub.online(0)
    hub.advance(115)
    assert hub.speaker(0).plays.size() == 2
    hub.advance(120)
    assert hub.state.verifyDeadline == 0
    assert hub.state.needResend == [:]
    assert hub.state.volSnapshot == ['1': 25]: 'Timeout discarded successful resend snapshot'
    assert hub.jobs.restoreVolumes.at == hub.start + 142000
    hub.advance(142)
    assert hub.speaker(0).restores*.volume == [25]
    assert hub.speaker(1).restores.empty: 'Abandoned offline speaker received a restore'
    assert !hub.state.volSnapshot
}

cases['all-offline timeout cannot restore abandoned speakers on a later timer'] = {
    def hub = new Hub(source)
    hub.offline()
    hub.play()
    hub.advance(120)
    assert !hub.state.volSnapshot
    assert hub.state.needResend == [:]
    hub.call('restoreVolumes')
    assert hub.speaker().restores.empty
}

int failures = 0
cases.each { String name, Closure scenario ->
    try {
        scenario()
        println "PASS: ${name}"
    } catch (Throwable failure) {
        failures++
        println "FAIL: ${name}\n${failure.class.simpleName}: ${failure.message}"
    }
}
println "${cases.size() - failures}/${cases.size()} passed (${source.path})"
if (failures) System.exit(1)
