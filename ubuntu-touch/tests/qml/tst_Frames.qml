import QtQuick 2.12
import QtTest 1.2
import "../../qml/js/Frames.js" as Frames

TestCase {
    name: "Frames"

    function test_hello() {
        compare(Frames.hello(), '{"t":"hello","v":1}')
    }

    function test_everyFrameIsOneLineOfJson() {
        var lines = [
            Frames.hello(), Frames.lifecycle("active"), Frames.borrow("r1", "auto", "a\nb c", 64), Frames.cancel("r1"),
            Frames.peers(true), Frames.peers(false), Frames.pairBegin("x\ny"), Frames.pairConfirm("865 412"), Frames.pairApprove(),
            Frames.revoke("n1"), Frames.ledger(0, 50), Frames.exportKind("ledger"), Frames.selftest(), Frames.shutdown()
        ]
        for (var i = 0; i < lines.length; i++) {
            verify(lines[i].indexOf("\n") < 0, "line " + i + " holds a raw line break")
            verify(lines[i].indexOf("\r") < 0)
            var o = JSON.parse(lines[i])
            verify(typeof o.t === "string")
        }
    }

    function test_borrowShape() {
        var o = JSON.parse(Frames.borrow("r7", "fake", "hi", 256.9))
        compare(o.t, "borrow")
        compare(o.rid, "r7")
        compare(o.model, "fake")
        compare(o.messages.length, 1)
        compare(o.messages[0].role, "user")
        compare(o.messages[0].content, "hi")
        compare(o.maxTokens, 256)
        compare(o.stream, true)
    }

    function test_integersOnly() {
        compare(Frames.ledger(1.9, 50.2), '{"t":"ledger","since":1,"limit":50}')
        compare(Frames.borrow("r", "m", "p", 3.5).indexOf("."), -1)
    }

    function test_loneSurrogatesAreScrubbedBeforeTheNodeSeesThem() {
        compare(Frames.scrub("a\uD800b"), "a�b")
        compare(Frames.scrub("a\uDC00b"), "a�b")
        compare(Frames.scrub("😀"), "😀")
        compare(Frames.scrub("x\uD83D"), "x�")
        var o = JSON.parse(Frames.borrow("r", "m", "bad\uD800", 1))
        compare(o.messages[0].content, "bad�")
    }

    function test_parseNode() {
        compare(Frames.parseNode('{"t":"state","node":"idle"}').node, "idle")
        compare(Frames.parseNode("not json"), null)
        compare(Frames.parseNode("[]"), null)
        compare(Frames.parseNode('{"x":1}'), null)
        compare(Frames.parseNode('{"t":5}'), null)
    }

    // S2: the model frames. The JVM decoder (UTC06) is the other half of these shapes.
    function test_theModelFramesHaveTheShapesTheNodeDecodes() {
        compare(Frames.catalogueList(), '{"t":"catalogue.list"}')
        compare(Frames.engineStatus(), '{"t":"engine.status"}')
        var sha = "a".repeat(64)
        compare(Frames.downloadStart("qwen3-0.6b", 639446688, sha), '{"t":"download.start","modelId":"qwen3-0.6b","bytes":639446688,"sha256":"' + sha + '"}')
        compare(Frames.downloadCancel("m"), '{"t":"download.cancel","modelId":"m"}')
        compare(Frames.engineVerify("m"), '{"t":"engine.verify","modelId":"m"}')
        var g = JSON.parse(Frames.generateStart("g1", "m", "hi\uD800", 128.7, 700.2))
        compare(g.t, "generate.start")
        compare(g.messages[0].content, "hi�")
        compare(g.params.maxTokens, 128)
        compare(g.params.temperaturePermille, 700)
        compare(Frames.generateCancel("g1"), '{"t":"generate.cancel","rid":"g1"}')
    }

    // S3: the mesh frames. The exact bytes are what the node's strict decoder accepts (MeshFramesTest.kt decodes the same shapes).
    function test_meshFrames() {
        compare(Frames.netList(), '{"t":"net.list"}')
        compare(Frames.netConfirm("wlan0"), '{"t":"net.confirm","id":"wlan0"}')
        compare(Frames.netUnconfirm("wlan0"), '{"t":"net.unconfirm","id":"wlan0"}')
        compare(Frames.pairOpen(), '{"t":"pair.open"}')
        compare(Frames.pairCancel(), '{"t":"pair.cancel"}')
        compare(Frames.pairTyped("123 456"), '{"t":"pair","op":"confirm","value":"123 456"}')
        compare(Frames.peerOp("abc", "suspend"), '{"t":"peer.op","peer":"abc","op":"suspend"}')
        compare(Frames.peerGrant("abc", true, false), '{"t":"peer.grant","peer":"abc","borrow":true,"status":false}')
        compare(Frames.peerGrant("abc", "yes", 1), '{"t":"peer.grant","peer":"abc","borrow":false,"status":false}', "only a real boolean grants")
        compare(Frames.peerEndpoint("abc", "192.168.1.20", 11436.9), '{"t":"peer.endpoint","peer":"abc","addr":"192.168.1.20","port":11436}')
    }

    function test_theLimitIsOneMiB() {
        compare(Frames.MAX_LINE_BYTES, 1048576)
    }
}
