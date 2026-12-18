import React, { useEffect, useState } from 'react';
import { btn, timeAgo } from '../lib';

// The Phones tab (Rust app): phones on the office network that watch the
// scale and get their own alerts from this PC. Turning it on takes a Save;
// pairing and removing a phone happen at once, as they are not settings.
export default function PhonesTab({ draft, patch }) {
  const p = draft.phones || {};
  const [list, setList] = useState({ listening: null, phones: [] });
  const [pairing, setPairing] = useState(null);
  const [error, setError] = useState('');
  const [, setNow] = useState(Date.now());
  const [steps, setSteps] = useState([]);
  const [showGet, setShowGet] = useState(false);

  useEffect(() => {
    const refresh = () => window.station.phones.list().then(setList);
    refresh();
    window.station.phones.appSteps?.().then(setSteps).catch(() => {});
    const off = window.station.phones.onChanged(refresh);
    // For "seen 2 min ago" and the code's countdown.
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => { off(); clearInterval(timer); window.station.phones.pairCancel(); };
  }, []);

  // A phone that paired takes the code with it.
  const count = list.phones.length;
  const [countAtPairing, setCountAtPairing] = useState(0);
  useEffect(() => { if (pairing && count > countAtPairing) setPairing(null); }, [count]);

  const startPairing = async () => {
    setError('');
    try {
      setCountAtPairing(count);
      setPairing(await window.station.phones.pairStart());
    } catch (err) { setError(err.message); }
  };
  const cancelPairing = () => { window.station.phones.pairCancel(); setPairing(null); };
  const remove = (phone) => window.station.phones.remove(phone.id);

  const left = pairing ? Math.max(0, Math.round((pairing.expiresAt - Date.now()) / 1000)) : 0;
  useEffect(() => { if (pairing && left === 0) setPairing(null); }, [left]);

  return (
    <div className="space-y-5">
      <div className="flex items-start justify-between gap-4 rounded-md border border-emerald-900 bg-emerald-950/40 p-3">
        <div>
          <h3 className="text-sm font-semibold text-emerald-200">Phones</h3>
          <p className="text-xs text-emerald-300/80 mt-0.5">Phones with the Falcon Scale app show the live weight and the camera, and buzz the moment a truck pulls onto the scale, while they are on this PC's network, and only then. Each phone chooses its alerts in the app.</p>
        </div>
        <label className="inline-flex items-center gap-2 text-sm whitespace-nowrap"><input type="checkbox" checked={!!p.enabled} onChange={(e) => patch('phones', { enabled: e.target.checked })} /> Let phones connect</label>
      </div>

      <p className="text-xs text-gray-400">
        {list.listening
          ? <>Listening for phones on port <span className="mono">{list.listening}</span>.</>
          : p.enabled ? 'Save to start listening for phones.' : 'Phones cannot connect to this PC.'}
      </p>

      {steps.length > 0 && (
        <section className="space-y-3">
          <div className="flex items-center justify-between">
            <div>
              <h3 className="text-sm font-semibold">Get the phone app</h3>
              <p className="text-xs text-gray-400">Scan these with the phone's camera. While the app is being tested, each person joins the test first.</p>
            </div>
            <button type="button" onClick={() => setShowGet(!showGet)} className={btn}>{showGet ? 'Hide' : '📲 Show QR codes'}</button>
          </div>
          {showGet && ['android', 'ios'].map((platform) => {
            const mine = steps.filter((st) => st.platform === platform);
            return (
              <div key={platform} className="rounded-md border border-gray-700 p-3 space-y-2">
                <h4 className="text-sm font-semibold">{platform === 'ios' ? 'iPhone' : 'Android'}</h4>
                {mine.length === 0
                  ? <p className="text-xs text-gray-500">Not ready yet.</p>
                  : (
                    <div className="flex flex-wrap gap-5">
                      {mine.map((st, i) => (
                        <div key={st.url} className="w-[180px] space-y-1">
                          <div className="bg-white rounded-md p-1 w-[180px] h-[180px] [&>svg]:w-full [&>svg]:h-full" dangerouslySetInnerHTML={{ __html: st.svg }} />
                          <p className="text-xs text-gray-300">{mine.length > 1 ? `${i + 1}. ` : ''}{st.text}</p>
                          <p className="text-[10px] text-gray-500 mono break-all select-text">{st.url}</p>
                        </div>
                      ))}
                    </div>
                  )}
              </div>
            );
          })}
        </section>
      )}

      <section className="space-y-3">
        <div className="flex items-center justify-between">
          <h3 className="text-sm font-semibold">Paired phones</h3>
          {!pairing && <button type="button" onClick={startPairing} disabled={!list.listening} className={btn}>📱 Add a phone</button>}
        </div>
        {error && <p className="text-xs text-red-400">{error}</p>}

        {pairing && (
          <div className="flex flex-wrap items-center gap-5 rounded-md border border-gray-700 p-4">
            <div className="bg-white rounded-md p-1 w-[220px] h-[220px]" dangerouslySetInnerHTML={{ __html: pairing.svg }} />
            <div className="space-y-2 text-sm">
              <p className="text-gray-300">In the Falcon Scale app on the phone, tap <b>Scan the PC's QR code</b> and scan this, or enter:</p>
              <p className="text-3xl font-semibold tracking-[0.3em] mono text-emerald-300">{pairing.code}</p>
              <p className="text-xs text-gray-400">PC <span className="mono">{pairing.hosts.join(' or ') || '(no network)'}</span>, port <span className="mono">{pairing.port}</span></p>
              <p className="text-xs text-gray-500">The phone must be on the same network. This code works once, for {Math.floor(left / 60)}:{String(left % 60).padStart(2, '0')} more.</p>
              <button type="button" onClick={cancelPairing} className={btn}>Cancel</button>
            </div>
          </div>
        )}

        {count === 0 && !pairing && <p className="text-xs text-gray-500">No phones paired yet.</p>}
        {count > 0 && (
          <div className="border border-gray-700 rounded-md divide-y divide-gray-800 text-sm">
            {list.phones.map((phone) => (
              <div key={phone.id} className="flex items-center justify-between gap-3 px-3 py-2">
                <div>
                  <div className="flex items-center gap-2">
                    <span className={`w-2 h-2 rounded-full ${phone.connected ? 'bg-emerald-400' : 'bg-gray-600'}`} />
                    <span>{phone.name}</span>
                    {phone.platform && <span className="text-[11px] text-gray-500">{phone.platform === 'ios' ? 'iPhone' : phone.platform === 'android' ? 'Android' : phone.platform}</span>}
                  </div>
                  <div className="text-[11px] text-gray-500 ml-4">
                    {phone.connected ? 'Connected now' : phone.lastSeenAt ? `Last connected ${timeAgo(phone.lastSeenAt)}` : 'Not connected'}
                    {' · '}paired {new Date(phone.pairedAt).toLocaleDateString()}
                  </div>
                </div>
                <button type="button" onClick={() => remove(phone)} className={btn}>Remove</button>
              </div>
            ))}
          </div>
        )}
        <p className="text-[11px] text-gray-500">Pair a phone with two or more PCs and it carries on through another when one is closed. A removed phone is disconnected at once and has to pair again.</p>
      </section>
    </div>
  );
}
