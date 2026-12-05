# Legge un report diagnostico JBD e decodifica il frame informativo della batteria.
"""Validate/decode a local BLE diagnosis report. Does not connect or send commands."""
import argparse,json
from pathlib import Path

# Valida e decodifica il frame informativo di base del BMS JBD.
def decode_basic(raw):
    frame=bytes.fromhex(raw)
    if len(frame)<7 or frame[0]!=0xDD or frame[1]!=3 or frame[-1]!=0x77:
        raise ValueError('Not a JBD basic-information frame')
    if len(frame)!=frame[3]+7:raise ValueError('Truncated or concatenated frame')
    if (sum(frame[2:-3])+int.from_bytes(frame[-3:-1],'big'))&0xffff:
        raise ValueError('Checksum mismatch')
    if frame[2]!=0:raise ValueError(f'BMS returned status {frame[2]}')
    p=frame[4:-3]
    if len(p)<23 or len(p)<23+2*p[22]:raise ValueError('Incomplete base fields or temperatures')
    word=lambda n:int.from_bytes(p[n:n+2],'big')
    v=word(0)/100;i=int.from_bytes(p[2:4],'big',signed=True)/100
    if not (0<v<=200 and 0<=p[19]<=100 and 1<=p[21]<=32 and p[22]<=16):
        raise ValueError('Values outside expected protocol bounds')
    return {'checksum_valid':True,'protocol':'JBD basic information 0x03','voltage_v':v,'current_a':i,
        'remaining_ah':word(4)/100,'capacity_ah':word(6)/100,'cycles':word(8),
        'soc_percent':p[19],'temperatures_c':[round((word(23+n*2)-2731)/10,1) for n in range(p[22])],
        'cell_count':p[21],'software_version':f'{p[18]>>4}.{p[18]&15}',
        'protection_bits':word(16),'fet_bits':p[20],'balance_bits':word(12)|(word(14)<<16),
        'extra_payload_bytes':len(p)-23-2*p[22]}

if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('report',type=Path);parser.add_argument('--output',type=Path)
    args=parser.parse_args();source=json.loads(args.report.read_text())
    if source.get('read_status')!='received_unvalidated':raise SystemExit('No completed read response')
    report=decode_basic(source['response_hex']);report['captured_at_ms']=source['finished_at_ms']
    text=json.dumps(report,indent=2)
    if args.output:args.output.write_text(text+'\n');args.output.chmod(0o600)
    print(text)
