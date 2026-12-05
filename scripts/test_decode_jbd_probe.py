# Prove di regressione per la validazione dei frame diagnostici JBD.
"""Protocol reference frame and corruption regression tests (no radio access)."""
import unittest
from decode_jbd_probe import decode_basic

# Published basic-info example from Heltec Software Board General Protocol V4.
FRAME='DD03001B1700000002D003E8000020780000000000001048030F020B760B82FBFF77'
# Suite di regressione dedicata a decodifica JBD.
class DecodeTest(unittest.TestCase):
    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_reference(self):
        r=decode_basic(FRAME)
        self.assertEqual((r['voltage_v'],r['current_a'],r['soc_percent'],r['remaining_ah'],r['capacity_ah']),(58.88,0,72,7.2,10))
        self.assertEqual(r['temperatures_c'],[20.3,21.5])
    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_corruption(self):
        for frame in (FRAME[:-2],FRAME.replace('1700','1701'),FRAME+'00',FRAME.replace('DD03','DD04')):
            with self.subTest(frame=frame),self.assertRaises(ValueError):decode_basic(frame)
    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_negative_current(self):
        frame=bytearray.fromhex(FRAME);frame[6:8]=(-123).to_bytes(2,'big',signed=True)
        frame[-3:-1]=((-sum(frame[2:-3]))&65535).to_bytes(2,'big')
        self.assertEqual(decode_basic(frame.hex())['current_a'],-1.23)
if __name__=='__main__':unittest.main()
