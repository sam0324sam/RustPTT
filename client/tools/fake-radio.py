"""A fake radio for the test server on this computer; it cannot connect anywhere else.

  fake-radio.py [--name N] [--password P] [--as NAME] action...
  actions: talk:SECONDS  wait:SECONDS      e.g.  talk:6 wait:2 talk:3

It asks for the floor before it talks and prints each event with the PC's clock (epoch seconds).
--password    another one than TEST_PASSWORD, to be refused
--as NAME     log in as the device that has NAME now: the server kicks that radio
Environment: TEST_PORT, TEST_PASSWORD; RUSTPTT_DATA_DIR (the server's, for --as);
FAKE_RADIO_VOICE, a file with one Opus packet (20 ms) in hex per line. Without it the voice is silence."""
import argparse, hashlib, json, os, socket, ssl, struct, sys, threading, time
HOST = '127.0.0.1'; PORT = int(os.environ['TEST_PORT'])
SILENCE = 'f8fffe'

def varint(n):
    out = b''
    while True:
        b = n & 127; n >>= 7
        out += bytes([b | 128]) if n else bytes([b])
        if not n: return out
def field(num, val):
    if isinstance(val, int): return varint(num << 3) + varint(val)
    if isinstance(val, str): val = val.encode()
    return varint(num << 3 | 2) + varint(len(val)) + val
def parse(b):
    d = {}; i = 0
    def rv():
        nonlocal i
        s = n = 0
        while True:
            c = b[i]; i += 1; n |= (c & 127) << s; s += 7
            if not c & 128: return n
    while i < len(b):
        k = rv()
        if k & 7 == 0: d[k >> 3] = rv()
        elif k & 7 == 2:
            n = rv(); d[k >> 3] = b[i:i+n]; i += n
        elif k & 7 == 5: i += 4
        elif k & 7 == 1: i += 8
        else: break
    return d
def mvar(n):  # Mumble's own varint
    if n < 0x80: return bytes([n])
    if n < 0x4000: return bytes([0x80 | n >> 8, n & 255])
    if n < 0x200000: return bytes([0xC0 | n >> 16, n >> 8 & 255, n & 255])
    return bytes([0xE0 | n >> 24, n >> 16 & 255, n >> 8 & 255, n & 255])

class Client:
    def __init__(self, name, password, device):
        c = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT); c.check_hostname = False; c.verify_mode = ssl.CERT_NONE
        self.s = c.wrap_socket(socket.create_connection((HOST, PORT)))
        self.lock = threading.Lock(); self.synced = threading.Event(); self.floor = {}; self.floor_ev = threading.Event()
        self.seq = 0; self.req = 0; self.rx = 0
        self.send(0, field(1, 0x010205) + field(2, 'test'))
        self.send(2, field(1, name) + field(2, password) + field(5, 1) + field(101, device))
        threading.Thread(target=self.read, daemon=True).start()
        threading.Thread(target=self.ping, daemon=True).start()
        if not self.synced.wait(5): sys.exit('no login')
    def log(self, *a): print(f'{time.time():.3f}', *a, flush=True)
    def send(self, t, b):
        with self.lock: self.s.sendall(struct.pack('>HI', t, len(b)) + b)
    def ping(self):
        while True: time.sleep(5); self.send(3, field(1, int(time.time())))
    def rd(self, n):
        b = b''
        while len(b) < n:
            c = self.s.recv(n - len(b))
            if not c: raise EOFError
            b += c
        return b
    def read(self):
        last = 0
        try:
            while True:
                t, n = struct.unpack('>HI', self.rd(6)); b = self.rd(n)
                if t == 5: self.synced.set(); self.log('synced', parse(b).get(1))
                elif t == 4: self.log('REJECT', b)
                elif t == 1:
                    if time.time() - last > 1: self.log('hears voice')
                    last = time.time(); self.rx += 1
                elif t == 103:
                    f = parse(b); self.log('floor', {1:'REQUEST',2:'GRANTED',3:'DENIED',4:'RELEASE',5:'TAKEN',6:'IDLE',7:'REVOKED'}.get(f.get(1)), 'session', f.get(3), f.get(5, b''))
                    if f.get(1) in (2, 3): self.floor = f; self.floor_ev.set()
        except (EOFError, OSError): self.log('disconnected')
    def talk(self, secs):
        self.req += 1; self.floor_ev.clear(); self.send(103, field(1, 1) + field(2, self.req))
        if not self.floor_ev.wait(3) or self.floor.get(1) != 2: self.log('no floor'); return
        n = int(secs * 50); t0 = time.perf_counter(); self.log('talk starts')
        for i in range(n):
            p = VOICE[i % len(VOICE)]; term = i == n - 1
            self.send(1, b'\x80' + mvar(self.seq) + mvar(len(p) | (0x2000 if term else 0)) + p); self.seq += 2
            d = t0 + (i + 1) * .02 - time.perf_counter()
            if d > 0: time.sleep(d)
        self.send(103, field(1, 4) + field(2, self.req)); self.log('talk ends')

def device_of(name):
    with open(os.path.join(os.environ['RUSTPTT_DATA_DIR'], 'names.json'), encoding='utf-8') as f:
        for r in json.load(f)['names']:
            if r['name'] == name: return r['device']
    sys.exit(f'the server knows no {name}')

if __name__ == '__main__':
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--name', default='PC'); ap.add_argument('--password', default=os.environ.get('TEST_PASSWORD', ''))
    ap.add_argument('--as', dest='as_name'); ap.add_argument('actions', nargs='*')
    a = ap.parse_args(); path = os.environ.get('FAKE_RADIO_VOICE')
    VOICE = [bytes.fromhex(l.split()[-1]) for l in (open(path) if path else [SILENCE]) if l.strip()]
    name = a.as_name or a.name
    c = Client(name, a.password, device_of(name) if a.as_name else hashlib.sha256(name.encode()).hexdigest()[:32])
    time.sleep(.3)
    for x in a.actions:
        k, v = x.split(':'); c.talk(float(v)) if k == 'talk' else time.sleep(float(v))
    c.log('voice packets heard', c.rx)
