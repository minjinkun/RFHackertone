package com.nyangi.proctor.detect

import com.nyangi.proctor.layout.Cell

/**
 * 실제 교실 사진 한 장(773x580, 7줄 5칸)에서 모델이 찾은 상자와 사람이 눈으로 센 자리.
 * 기준 0.2, 2x2로 나눠 찾았다. null은 교탁이다. 사진은 저장소에 넣지 않는다.
 */
val realRoom: List<Pair<Area, Cell?>> = listOf(
    Area(.1186f, .5398f, .7818f, 1f) to null,
    Area(.0004f, .5743f, .2501f, .9484f) to Cell(0, 1),
    Area(.6873f, .5516f, .9662f, .7667f) to Cell(0, 3),
    Area(.4056f, .4511f, .5428f, .5387f) to Cell(1, 2),
    Area(.1281f, .3389f, .2317f, .4380f) to Cell(3, 0),
    Area(.7787f, .4204f, .9355f, .5572f) to Cell(1, 4),
    Area(.0372f, .3655f, .1795f, .4781f) to Cell(2, 0),
    Area(.7352f, .3867f, .8555f, .4977f) to Cell(2, 4),
    Area(.9272f, .5087f, .9998f, .7178f) to Cell(0, 4),
    Area(.1522f, .4390f, .3368f, .5420f) to Cell(1, 1),
    Area(.0002f, .4263f, .0892f, .5234f) to Cell(1, 0),
    Area(.6743f, .3474f, .7401f, .4443f) to Cell(3, 4),
    Area(.6059f, .4416f, .7475f, .5343f) to Cell(1, 3),
    Area(.5563f, .3790f, .6518f, .5029f) to Cell(2, 3),
    Area(.4274f, .3924f, .5248f, .4488f) to Cell(2, 2),
    Area(.2583f, .3825f, .3833f, .5067f) to Cell(2, 1),
    Area(.4307f, .3509f, .5049f, .3937f) to Cell(3, 2),
    Area(.5344f, .3503f, .6169f, .4463f) to Cell(3, 3),
    Area(.2026f, .3197f, .2709f, .3780f) to Cell(4, 0),
    Area(.3277f, .3283f, .4037f, .3521f) to Cell(4, 1),
    Area(.5997f, .3065f, .6332f, .3530f) to Cell(6, 4),
    Area(.4322f, .3301f, .4939f, .3518f) to Cell(4, 2),
    Area(.4425f, .3022f, .4884f, .3129f) to Cell(6, 2),
    Area(.2707f, .2962f, .3207f, .3446f) to Cell(6, 0),
    Area(.3128f, .3517f, .3949f, .4469f) to Cell(3, 1),
    Area(.3526f, .3149f, .4145f, .3586f) to Cell(5, 1),
    Area(.5096f, .2982f, .5603f, .3173f) to Cell(6, 3),
    Area(.6374f, .3299f, .7035f, .3978f) to Cell(4, 4),
    Area(.3485f, .2933f, .4202f, .3488f) to Cell(6, 1),
    Area(.2425f, .3056f, .2991f, .3740f) to Cell(5, 0),
    Area(.5287f, .3333f, .5857f, .3530f) to Cell(4, 3),
    Area(.5199f, .3163f, .5708f, .3847f) to Cell(5, 3),
    Area(.6154f, .3185f, .6669f, .3802f) to Cell(5, 4),
    Area(.4376f, .3111f, .4944f, .3481f) to Cell(5, 2),
)
