# cards.onnx

Card-corner detector (MobileNetV3-Large backbone from torchvision, BSD-3-Clause, ImageNet weights;
CenterNet-style heads trained here).

1. Trained on synthetic scenes only by `tools/cards/train_detector.py` (`tools/cards/cards_synth.py`):
   the Wikimedia Commons "English pattern" deck by Dmitry Fomin (CC0) and procedurally drawn decks
   (`tools/cards/procedural_cards.py`).
2. Fine-tuned by `tools/cards/train_real.py` on real photos mixed with synthetic scenes: run 1 for 8
   passes, then run 2 for 4 passes with close-up crops (`--zoom-min 0.15 --lr 2e-4`). The real photos
   are **"poker cards" from Roboflow 100** by Team Roboflow and Augmented Startups,
   https://universe.roboflow.com/roboflow-100/poker-cards-cxcvz, licensed
   [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) (mirrored on Hugging Face as
   LibreYOLO/poker-cards-cxcvz). Changes made to that data: its card labels were corrected (they are
   off by one class) and corner-index boxes were derived from its card boxes (`tools/cards/real_labels.py`).

Scores (the phone's rule: six views, 3 votes at 0.35 or one view at 0.9), before and after fine-tuning:

| Test | Synthetic only | Now |
|---|---|---|
| 167 RF100 photos held out by time, 706 cards | 514 found, 57 wrong | 702 found, 0 wrong |
| 7 real photos in `core/src/test/resources/cards`, 20 cards | 10 found, 0 wrong | 10 found, 0 wrong |

All RF100 photos show one deck, so the first row mostly shows that deck. Extreme close-ups (the full
house and hole-card test photos) are still missed.

Input `image` [1,3,480,640] RGB, ImageNet-normalised. Outputs: `heat` [1,52,60,80] (sigmoid),
`size` [1,2,60,80], `offset` [1,2,60,80]. Classes: rank*4+suit, ranks 2..A, suits s h d c.

Stored with float16 weights (`tools/fp16_weights.py`, 13.6 -> 6.9 MB). It still computes in float32;
the scores above are unchanged (702/706 found, 0 wrong on the held-out photos).
